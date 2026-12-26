package com.example.universalmediainstaller.core

import android.content.Context
import android.net.ConnectivityManager
import com.example.universalmediainstaller.download.DownloadService
import com.example.universalmediainstaller.model.DownloadItem
import com.example.universalmediainstaller.model.DownloadSettings
import com.example.universalmediainstaller.model.DownloadStatus
import com.example.universalmediainstaller.model.Platform
import com.example.universalmediainstaller.util.PlatformDetector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** One place to add links to the queue, used by the screen, playlists, sharing, shortcuts and history. */
object Downloads {

    /** Returns false when the same link is already waiting or downloading. */
    fun enqueue(
        context: Context,
        url: String,
        settings: DownloadSettings = AppSettings.defaultSettings(context),
        title: String = "",
        thumbnailUrl: String = "",
        platform: Platform = PlatformDetector.detect(url)
    ): Boolean {
        val busy = DownloadRepository.items.value.any {
            it.url == url && (it.status == DownloadStatus.QUEUED || it.status.isActive)
        }
        if (busy) return false
        val item = DownloadItem(
            id = UUID.randomUUID().toString(),
            url = url,
            settings = settings,
            title = title.ifBlank { url },
            thumbnailUrl = thumbnailUrl,
            platform = platform
        )
        DownloadRepository.add(item)
        AppLog.log(AppLog.Level.INFO, "En cola: ${item.title}")
        DownloadService.processQueue(context)
        return true
    }

    /** True when the phone has no connection or only a metered one (mobile data). */
    fun isOnMeteredNetwork(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        return cm.activeNetwork == null || cm.isActiveNetworkMetered
    }
}

/** Every finished download, kept between app launches (files/history.json). */
object HistoryStore {
    data class Entry(
        val url: String,
        val title: String,
        val platform: String,
        val thumbnailUrl: String,
        val format: String,
        val fileUri: String,
        val fileName: String,
        val mime: String,
        val timeMs: Long
    )

    private const val MAX = 500
    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries.asStateFlow()
    @Volatile private var loaded = false

    private fun file(c: Context) = File(c.applicationContext.filesDir, "history.json")

    @Synchronized
    fun load(c: Context) {
        if (loaded) return
        loaded = true
        _entries.value = runCatching {
            val arr = JSONArray(file(c).readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Entry(
                    o.optString("url"), o.optString("title"), o.optString("platform"), o.optString("thumb"),
                    o.optString("format"), o.optString("uri"), o.optString("name"), o.optString("mime"), o.optLong("time")
                )
            }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun add(c: Context, e: Entry) {
        load(c)
        _entries.value = (listOf(e) + _entries.value).take(MAX)
        save(c)
    }

    @Synchronized
    fun remove(c: Context, e: Entry) {
        _entries.value = _entries.value - e
        save(c)
    }

    @Synchronized
    fun clear(c: Context) {
        _entries.value = emptyList()
        save(c)
    }

    private fun save(c: Context) {
        val arr = JSONArray()
        _entries.value.forEach { e ->
            arr.put(
                JSONObject()
                    .put("url", e.url).put("title", e.title).put("platform", e.platform).put("thumb", e.thumbnailUrl)
                    .put("format", e.format).put("uri", e.fileUri).put("name", e.fileName).put("mime", e.mime)
                    .put("time", e.timeMs)
            )
        }
        runCatching { file(c).writeText(arr.toString()) }
    }
}

/**
 * Sessions the user started in the in-app browser (Ajustes → Cuentas), saved as
 * Netscape cookie files that yt-dlp reads with --cookies.
 */
object CookieStore {
    /** [sessionCookie] only exists once the user has actually signed in. */
    enum class Site(
        val label: String, val loginUrl: String, val domains: List<String>, val sessionCookie: String,
        vararg val platforms: Platform
    ) {
        INSTAGRAM("Instagram", "https://www.instagram.com/accounts/login/", listOf("instagram.com"), "sessionid", Platform.INSTAGRAM),
        FACEBOOK("Facebook", "https://m.facebook.com/login/", listOf("facebook.com"), "c_user", Platform.FACEBOOK),
        X("X / Twitter", "https://x.com/i/flow/login", listOf("x.com", "twitter.com"), "auth_token", Platform.TWITTER),
        TIKTOK("TikTok", "https://www.tiktok.com/login", listOf("tiktok.com"), "sessionid", Platform.TIKTOK),
        REDDIT("Reddit", "https://www.reddit.com/login/", listOf("reddit.com"), "reddit_session", Platform.REDDIT),
        THREADS("Threads", "https://www.threads.net/login", listOf("threads.net", "instagram.com"), "sessionid", Platform.THREADS);

        companion object {
            fun forPlatform(p: Platform) = values().firstOrNull { p in it.platforms }
        }
    }

    private fun dir(c: Context) = File(c.applicationContext.filesDir, "cookies").apply { mkdirs() }
    fun file(c: Context, site: Site) = File(dir(c), "${site.name.lowercase()}.txt")
    fun isLoggedIn(c: Context, site: Site) = file(c, site).let { it.exists() && it.length() > 0 }

    /** Cookie file to pass to yt-dlp for this platform, if the user is signed in. */
    fun fileFor(c: Context, platform: Platform): File? =
        Site.forPlatform(platform)?.let { file(c, it) }?.takeIf { it.exists() && it.length() > 0 }

    /**
     * Writes the WebView's cookies for [site] in the Netscape format. Returns how many were
     * saved, or 0 when the site's session cookie is missing (the user hasn't signed in).
     */
    fun saveFromWebView(c: Context, site: Site): Int {
        val cm = android.webkit.CookieManager.getInstance()
        cm.flush()
        val expiry = System.currentTimeMillis() / 1000 + 365L * 24 * 3600
        val lines = mutableListOf("# Netscape HTTP Cookie File")
        for (domain in site.domains) {
            val raw = cm.getCookie("https://www.$domain") ?: cm.getCookie("https://$domain") ?: continue
            raw.split(";").map { it.trim() }.filter { it.contains('=') }.forEach { pair ->
                val name = pair.substringBefore('=')
                val value = pair.substringAfter('=')
                lines += listOf(".$domain", "TRUE", "/", "TRUE", expiry.toString(), name, value).joinToString("\t")
            }
        }
        if (lines.none { it.split("\t").getOrNull(5) == site.sessionCookie }) return 0
        val count = lines.size - 1
        if (count > 0) file(c, site).writeText(lines.joinToString("\n") + "\n")
        return count
    }

    fun logout(c: Context, site: Site) {
        file(c, site).delete()
        val cm = android.webkit.CookieManager.getInstance()
        for (domain in site.domains) {
            cm.getCookie("https://www.$domain")?.split(";")?.map { it.trim().substringBefore('=') }?.forEach { name ->
                cm.setCookie("https://www.$domain", "$name=; Max-Age=0; Domain=.$domain; Path=/")
            }
        }
        cm.flush()
    }
}
