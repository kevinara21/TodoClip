package com.example.universalmediainstaller.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** What the post said (title, description with its hashtags, author), kept with each saved file to share it too. */
object Captions {
    private const val MAX = 500

    /** Written by yt-dlp next to the video. */
    const val YTDLP_FILE = "caption.info"
    const val YTDLP_TEMPLATE = "%(.{title,description,uploader})j"
    /** Written by gallery-dl next to the photos. */
    const val GALLERY_FILE = "info.json"

    private fun file(c: Context) = File(c.applicationContext.filesDir, "captions.json")

    @Synchronized
    private fun read(c: Context): List<JSONObject> = runCatching {
        JSONArray(file(c).readText()).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
    }.getOrDefault(emptyList())

    @Synchronized
    fun save(c: Context, uris: List<String>, text: String) {
        if (text.isBlank()) return
        val new = uris.map { JSONObject().put("uri", it).put("text", text) }
        val all = (new + read(c).filter { it.optString("uri") !in uris }).take(MAX)
        runCatching { file(c).writeText(JSONArray(all).toString()) }
    }

    /** For files from before texts were kept, the title in the history. */
    fun of(c: Context, uri: String): String {
        read(c).firstOrNull { it.optString("uri") == uri }?.let { return it.optString("text") }
        HistoryStore.load(c)
        val old = HistoryStore.entries.value.firstOrNull { it.fileUri == uri } ?: return ""
        // Galleries only have a title made by this app: "TikTok · 3 fotos".
        return if (old.title == old.url || old.title.startsWith(old.platform + " · ")) "" else old.title
    }

    /** From the last line, as a download that was resumed writes it again. */
    fun fromYtDlp(f: File): String = runCatching {
        val o = JSONObject(f.readLines().last { it.isNotBlank() })
        fun text(k: String) = if (o.isNull(k)) "" else o.optString(k)
        compose(text("title"), text("description"), text("uploader"))
    }.getOrDefault("")

    /** Each site has its own names for the same thing. */
    fun fromGallery(f: File): String = runCatching {
        val o = JSONObject(f.readText())
        fun text(vararg keys: String) = keys.firstNotNullOfOrNull { k -> (o.opt(k) as? String)?.takeIf { it.isNotBlank() } }.orEmpty()
        val author = o.opt("author") ?: o.opt("user")
        val name = (author as? JSONObject)?.let { a -> listOf("nickname", "nick", "name", "uniqueId").map { a.optString(it) }.firstOrNull { it.isNotBlank() } }
            ?: author as? String ?: text("fullname", "username", "uploader")
        compose(text("title"), text("description", "desc", "content", "caption"), name)
    }.getOrDefault("")

    /** Leaves out titles that only repeat the start of the description or that the site makes up. */
    fun compose(title: String, description: String, author: String): String {
        fun plain(s: String) = s.replace(Regex("\\s+"), " ").trim()
        val body = description.trim()
        val start = plain(title).trimEnd('.', '…').trim()
        val madeUp = Regex("^(Video|Photo|Post|Reel|Story|TikTok (?:video|photo|audio)) (by |#).*", RegexOption.IGNORE_CASE).matches(start) ||
            Regex("^[\\d.,]+[KMB]? (views|reactions|visualizaciones|reacciones)\\b.*", RegexOption.IGNORE_CASE).matches(start)
        val head = title.trim().takeUnless { start.isEmpty() || (body.isNotEmpty() && (madeUp || plain(body).contains(start, true))) }
        return listOfNotNull(head, body.ifEmpty { null }, author.trim().ifEmpty { null }).joinToString("\n\n")
    }
}
