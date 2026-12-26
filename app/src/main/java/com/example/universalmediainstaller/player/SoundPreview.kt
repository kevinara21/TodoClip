package com.example.universalmediainstaller.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import org.json.JSONObject

/** An address that can be played directly, with the headers its site asks for. */
data class StreamSource(val url: String, val headers: Map<String, String> = emptyMap(), val isHls: Boolean = false)

/** Finds, in what yt-dlp says about a link, the lightest streams that have sound. */
object PreviewStreams {
    /** Parts of a Set-Cookie line that are not cookies. */
    private val cookieAttributes = setOf("domain", "path", "expires", "secure", "httponly", "samesite", "max-age", "version", "port")

    /** Best first. [soundTrackIsMusic] is for TikTok, whose loose audio is the song and not the video's own sound. */
    fun from(info: JSONObject, soundTrackIsMusic: Boolean): List<StreamSource> {
        val formats = info.optJSONArray("formats") ?: return emptyList()
        return (0 until formats.length()).mapNotNull { formats.optJSONObject(it) }.mapNotNull { f ->
            val protocol = f.optString("protocol")
            val hls = protocol.startsWith("m3u8")
            if (!hls && protocol != "http" && protocol != "https") return@mapNotNull null
            if (f.optString("acodec") == "none" || !f.optString("url").startsWith("http")) return@mapNotNull null
            val audioOnly = f.optString("vcodec") == "none"
            val rank = when {
                f.optInt("preference") <= -2 -> 9 // watermarked and other last resorts
                audioOnly && soundTrackIsMusic -> 5
                audioOnly && !hls -> 0
                !hls -> 1
                audioOnly -> 2
                else -> 3
            }
            rank * 100_000.0 + (f.optDouble("tbr").takeIf { !it.isNaN() } ?: 50_000.0).coerceIn(0.0, 90_000.0) to source(f, hls)
        }.sortedBy { it.first }.map { it.second }.take(4)
    }

    private fun source(f: JSONObject, hls: Boolean): StreamSource {
        val headers = mutableMapOf<String, String>()
        f.optJSONObject("http_headers")?.let { h -> h.keys().forEach { headers[it] = h.optString(it) } }
        cookies(f.optString("cookies")).takeIf { it.isNotEmpty() }?.let { headers["Cookie"] = it }
        return StreamSource(f.optString("url"), headers, hls)
    }

    /** "a=1; Domain=.x.com; Path=/; b="2="; …" → "a=1; b=2=". The quotes are yt-dlp's; sites refuse them. */
    fun cookies(raw: String) = raw.split(";").map { it.trim() }
        .filter { it.contains('=') && it.substringBefore('=').lowercase() !in cookieAttributes }
        .joinToString("; ") { c ->
            val value = c.substringAfter('=')
            if (value.length < 2 || !value.startsWith('"') || !value.endsWith('"')) c
            else c.substringBefore('=') + "=" + value.substring(1, value.length - 1).replace(Regex("""\\(.)"""), "$1")
        }
}

/** Plays the sound of a link that has just been analyzed, over and over, without downloading it. */
@OptIn(UnstableApi::class)
class SoundPreview(private val ctx: Context, private val onChanged: (Boolean) -> Unit) {
    private var player: ExoPlayer? = null
    private var sources: List<StreamSource> = emptyList()

    val isPlaying get() = player?.playWhenReady == true

    /** Tries each source until one works. */
    fun play(from: List<StreamSource>) {
        stop()
        sources = from
        playNext()
    }

    private fun playNext() {
        player?.release()
        player = null
        val s = sources.firstOrNull() ?: return onChanged(false)
        sources = sources.drop(1)
        val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).setDefaultRequestProperties(s.headers)
        s.headers["User-Agent"]?.let { http.setUserAgent(it) }
        player = ExoPlayer.Builder(ctx).setMediaSourceFactory(DefaultMediaSourceFactory(http)).build().apply {
            trackSelectionParameters = trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            setHandleAudioBecomingNoisy(true)
            repeatMode = Player.REPEAT_MODE_ONE
            addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) = playNext()
                // Another app took the sound, or the headphones were unplugged.
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = onChanged(playWhenReady)
            })
            setMediaItem(MediaItem.Builder().setUri(s.url).apply { if (s.isHls) setMimeType(MimeTypes.APPLICATION_M3U8) }.build())
            prepare()
            play()
        }
        onChanged(true)
    }

    fun stop() {
        sources = emptyList()
        val old = player ?: return
        player = null
        old.release()
        onChanged(false)
    }
}
