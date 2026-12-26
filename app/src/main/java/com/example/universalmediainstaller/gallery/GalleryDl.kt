package com.example.universalmediainstaller.gallery

import android.content.Context
import android.net.Uri
import com.example.universalmediainstaller.core.AppLog
import com.example.universalmediainstaller.core.CookieStore
import com.example.universalmediainstaller.core.Engine
import com.example.universalmediainstaller.util.PlatformDetector
import com.example.universalmediainstaller.util.ProfilePhoto
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Runs gallery-dl (images, carousels, stories, galleries) with the Python that ships
 * with the yt-dlp engine. gallery-dl and its libraries come from assets/gallerydl.zip
 * and are unpacked once.
 */
object GalleryDl {
    private const val ASSET = "gallerydl.zip"
    private const val VERSION = "1.32.22"

    data class Result(val exitCode: Int, val stdout: List<String>, val errorTail: String)

    /** What a link contains, from a dry run that only lists the media URLs. */
    data class Info(val urls: List<String>, private val music: String? = null) {
        val images get() = urls.count { kindOf(it) == Kind.IMAGE }
        val videos get() = urls.count { it != music && kindOf(it) == Kind.VIDEO }
        /** Where the song of a photo post is. */
        val song get() = music ?: urls.firstOrNull { kindOf(it) == Kind.OTHER }
        /** Pictures plus one song: a photo post, saved as a single video. */
        val isSlideshow get() = images > 0 && videos == 0 && urls.size == images + 1
        val pictures get() = urls.filter { kindOf(it) == Kind.IMAGE }
        val firstImage get() = urls.firstOrNull { kindOf(it) == Kind.IMAGE }
    }

    enum class Kind { IMAGE, VIDEO, OTHER }

    fun kindOf(url: String): Kind {
        if (url.startsWith("ytdl:")) return Kind.VIDEO
        val ext = Uri.parse(url).lastPathSegment.orEmpty().substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg", "png", "webp", "gif", "heic", "avif", "bmp" -> Kind.IMAGE
            "mp4", "webm", "mov", "m4v", "m3u8", "mkv" -> Kind.VIDEO
            else -> Kind.OTHER
        }
    }

    /**
     * Links that are photos or collections rather than a single video: these go straight
     * to gallery-dl. Other links try yt-dlp first and fall back here when it finds no video.
     */
    fun prefers(url: String): Boolean {
        val u = Uri.parse(url)
        val host = u.host.orEmpty().removePrefix("www.").removePrefix("m.")
        val path = u.path.orEmpty()
        return when {
            ProfilePhoto.isPhotoLink(url) -> true
            host.endsWith("instagram.com") ->
                !path.startsWith("/reel") && !path.startsWith("/tv/") // posts, carousels, stories, highlights, profiles
            host.endsWith("tiktok.com") -> path.contains("/photo/")
            host.endsWith("imgur.com") || host.endsWith("deviantart.com") || host.endsWith("artstation.com") ||
                host.endsWith("tumblr.com") || host.endsWith("flickr.com") || host.endsWith("pixiv.net") -> true
            // Single pins may be videos (yt-dlp first); boards and profiles are galleries.
            host.endsWith("pinterest.com") -> !path.startsWith("/pin/")
            else -> false
        }
    }

    /** Errors from gallery-dl that mean "this isn't something I can download". */
    fun isUnsupported(error: String) = error.contains("Unsupported URL", true) || error.contains("No suitable extractor", true)

    private fun dir(ctx: Context) = File(ctx.noBackupFilesDir, "gallerydl")

    @Synchronized
    private fun ensureInstalled(ctx: Context) {
        val dir = dir(ctx)
        val marker = File(dir, "VERSION")
        if (marker.exists() && marker.readText() == VERSION) return
        dir.deleteRecursively()
        dir.mkdirs()
        ctx.assets.open(ASSET).use { raw ->
            ZipInputStream(raw).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val out = File(dir, entry.name)
                    // Stay inside the target folder.
                    if (!out.canonicalPath.startsWith(dir.canonicalPath + File.separator)) continue
                    if (entry.isDirectory) out.mkdirs() else {
                        out.parentFile?.mkdirs()
                        out.outputStream().use { zip.copyTo(it) }
                    }
                }
            }
        }
        marker.writeText(VERSION)
        AppLog.log(AppLog.Level.INFO, "gallery-dl $VERSION listo")
    }

    /** Base options plus the user's saved session for the site, if any. */
    fun commonArgs(ctx: Context, url: String): List<String> = buildList {
        add("--no-colors")
        CookieStore.fileFor(ctx, PlatformDetector.detect(url))?.let { addAll(listOf("--cookies", it.absolutePath)) }
    }

    private val instagramPost = Regex("""instagram\.com/(?:[^/?#]+/)?(?:p|reels?)/""", RegexOption.IGNORE_CASE)

    /** Only for single posts: in a whole profile the songs of its videos would come as extra files. */
    private fun hasMusic(url: String) = instagramPost.containsMatchIn(url)
    fun musicArgs(url: String): List<String> = if (hasMusic(url)) listOf("-o", "extractor.instagram.audio=merged") else emptyList()

    /** TikTok songs come unless told otherwise; Instagram ones only with [musicArgs]. */
    val NO_MUSIC = listOf("-o", "extractor.tiktok.audio=false")

    /** Blocking. [onLine] gets every stdout line (gallery-dl prints each saved file's path). */
    fun run(
        ctx: Context,
        args: List<String>,
        onStarted: (Process) -> Unit = {},
        onLine: (String) -> Unit = {}
    ): Result {
        Engine.ensureInit(ctx)
        ensureInstalled(ctx)
        val base = File(ctx.noBackupFilesDir, "youtubedl-android")
        val packages = File(base, "packages")
        val pythonHome = File(packages, "python/usr")
        // yt-dlp's program is a zip Python can import, used by gallery-dl for some videos.
        val ytdlp = File(base, "yt-dlp/yt-dlp")
        val pythonPath = listOfNotNull(dir(ctx).absolutePath, ytdlp.takeIf { it.exists() }?.absolutePath).joinToString(":")

        val pb = ProcessBuilder(listOf(File(ctx.applicationInfo.nativeLibraryDir, "libpython.so").absolutePath, "-m", "gallery_dl") + args)
        pb.environment().apply {
            this["LD_LIBRARY_PATH"] = listOf("python", "ffmpeg", "aria2c").joinToString(":") { File(packages, "$it/usr/lib").absolutePath }
            this["PYTHONHOME"] = pythonHome.absolutePath
            this["PYTHONPATH"] = pythonPath
            this["SSL_CERT_FILE"] = File(pythonHome, "etc/tls/cert.pem").absolutePath
            this["HOME"] = ctx.filesDir.absolutePath
            this["TMPDIR"] = ctx.cacheDir.absolutePath
            this["PYTHONIOENCODING"] = "utf-8"
            this["PYTHONUNBUFFERED"] = "1"
            this["PATH"] = (this["PATH"] ?: "") + ":" + ctx.applicationInfo.nativeLibraryDir
        }
        val process = pb.start()
        onStarted(process)

        val errTail = ArrayDeque<String>()
        val errReader = Thread {
            process.errorStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    synchronized(errTail) {
                        errTail.addLast(line)
                        if (errTail.size > 30) errTail.removeFirst()
                    }
                }
            }
        }.apply { start() }

        val out = mutableListOf<String>()
        process.inputStream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                out += line
                onLine(line)
            }
        }
        val code = process.waitFor()
        errReader.join(2000)
        return Result(code, out, synchronized(errTail) { errTail.joinToString("\n") })
    }

    /** Lists the media in [url] without downloading. Throws with a readable message on failure. */
    fun analyze(ctx: Context, url: String): Info {
        if (hasMusic(url)) return analyzeWithMusic(ctx, url)
        val r = run(ctx, commonArgs(ctx, url) + listOf(
            // "-g" does not follow a short link: it only prints the address of the post.
            if (TikTokPhotos.isShortLink(url)) "-G" else "-g", "--range", "1-300", url))
        val urls = r.stdout.map { it.trim() }.filter { it.startsWith("http") || it.startsWith("ytdl:") }
        if (urls.isEmpty()) throw IllegalStateException(friendlyError(r.errorTail, url))
        return Info(urls)
    }

    /** The address of a song looks like a video's, so ask gallery-dl what each one is. */
    private fun analyzeWithMusic(ctx: Context, url: String): Info {
        val r = run(ctx, commonArgs(ctx, url) + musicArgs(url) + listOf("-N", KINDS_FORMAT, "--range", "1-300", url))
        return parseKinds(r.stdout) ?: throw IllegalStateException(friendlyError(r.errorTail, url))
    }

    const val KINDS_FORMAT = "UMD {audio_url:?A / /}{video_url:?V / /}{display_url:?I / /}"

    /** Lines of [KINDS_FORMAT]; songs and videos also carry their cover, which is not a file. Null if there are none. */
    fun parseKinds(lines: List<String>): Info? {
        var song: String? = null
        var hasVideo = false
        val urls = lines.filter { it.startsWith("UMD ") }.mapNotNull { line ->
            val parts = line.trim().split(' ')
            parts.getOrNull(2)?.also {
                if (parts[1] == "A") song = it
                if (parts[1] == "V") hasVideo = true
            }
        }
        // With videos the song is already in them.
        val kept = if (hasVideo) urls - listOfNotNull(song).toSet() else urls
        return if (kept.isEmpty()) null else Info(kept, song?.takeIf { it in kept })
    }

    fun friendlyError(log: String, url: String): String {
        val site = PlatformDetector.detect(url).label
        return when {
            log.isBlank() -> "No se encontraron imágenes ni videos en este enlace."
            isUnsupported(log) -> "Este sitio no es compatible con la descarga de imágenes."
            log.contains("login", true) || log.contains("authenticat", true) || log.contains("401") ||
                log.contains("cookies", true) -> "$site requiere iniciar sesión. Hágalo en Ajustes → Cuentas e inténtelo de nuevo."
            log.contains("429") || log.contains("rate limit", true) -> "$site está limitando las descargas. Espere unos minutos."
            // Instagram also answers "not found" for existing profiles when there is no session.
            ProfilePhoto.isPhotoLink(url) && log.contains("not be found", true) ->
                "No se encontró el perfil. Si el nombre es correcto, inicie sesión en Ajustes → Cuentas e inténtelo de nuevo."
            log.contains("404") || log.contains("not found", true) -> "No se encontró la publicación. Es posible que se haya eliminado o que sea privada."
            log.contains("private", true) -> "La cuenta es privada. Inicie sesión con una cuenta que la siga."
            else -> log.lines().lastOrNull { it.contains("error", true) }
                ?.substringAfter("]: ")?.substringAfter("] ")?.take(200)
                ?: "No se pudo leer el enlace."
        }
    }
}
