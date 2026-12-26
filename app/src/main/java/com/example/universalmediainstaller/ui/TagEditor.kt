package com.example.universalmediainstaller.ui

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.example.universalmediainstaller.convert.FFmpegRunner
import com.example.universalmediainstaller.core.AppLog
import com.example.universalmediainstaller.core.Engine
import com.example.universalmediainstaller.download.MediaStorage
import com.example.universalmediainstaller.download.MediaStorage.LibraryEntry
import java.io.File

/** Reads and rewrites title / artist / album / cover of a music file with FFmpeg (no re-encoding). */
object TagEditor {
    data class Tags(val title: String, val artist: String, val album: String)

    private val EDITABLE = setOf("mp3", "m4a", "flac", "ogg", "opus", "mp4", "mkv")
    private val COVER_OK = setOf("mp3", "m4a", "flac", "mp4")

    fun canEdit(entry: LibraryEntry) = ext(entry) in EDITABLE
    fun canSetCover(entry: LibraryEntry) = ext(entry) in COVER_OK

    private fun ext(entry: LibraryEntry) = entry.name.substringAfterLast('.', "").lowercase()

    fun read(ctx: Context, uri: Uri): Tags {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(ctx, uri)
            Tags(
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE).orEmpty(),
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty(),
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM).orEmpty()
            )
        } catch (_: Exception) {
            Tags("", "", "")
        } finally {
            runCatching { mmr.release() }
        }
    }

    /**
     * Blocking. Writes the new tags (and [cover], if given) into the file in place.
     * Returns null on success or a message for the user.
     */
    fun write(ctx: Context, entry: LibraryEntry, tags: Tags, cover: Uri?): String? {
        val work = File(ctx.cacheDir, "tags").apply { deleteRecursively(); mkdirs() }
        try {
            Engine.ensureInit(ctx)
            val e = ext(entry)
            val input = File(work, "in.$e")
            ctx.contentResolver.openInputStream(entry.uri)?.use { src -> input.outputStream().use { src.copyTo(it) } }
                ?: return "No se pudo leer el archivo."
            val coverFile = cover?.let { c ->
                File(work, "cover.img").also { f ->
                    ctx.contentResolver.openInputStream(c)?.use { src -> f.outputStream().use { src.copyTo(it) } }
                }
            }
            val output = File(work, "out.$e")
            val args = mutableListOf("-hide_banner", "-nostdin", "-y", "-i", input.absolutePath)
            if (coverFile != null) {
                args += listOf("-i", coverFile.absolutePath, "-map", "0:a", "-map", "1:v", "-c:a", "copy", "-c:v", "mjpeg",
                    "-vf", "scale='min(1000,iw)':-2", "-disposition:v:0", "attached_pic")
            } else {
                args += listOf("-map", "0", "-c", "copy")
            }
            args += listOf("-metadata", "title=${tags.title}", "-metadata", "artist=${tags.artist}", "-metadata", "album=${tags.album}")
            if (e == "mp3") args += listOf("-id3v2_version", "3")
            args += output.absolutePath

            val result = FFmpegRunner.run(ctx, args)
            if (result.exitCode != 0 || !output.exists() || output.length() == 0L) {
                AppLog.log(AppLog.Level.ERROR, "Etiquetas: " + result.log.lines().takeLast(2).joinToString(" | ").take(300))
                return "No se pudieron guardar las etiquetas."
            }
            // Overwrite the original; files from an older install may not be writable, then save a copy.
            val replaced = runCatching {
                ctx.contentResolver.openOutputStream(entry.uri, "wt")?.use { out -> output.inputStream().use { it.copyTo(out) } } != null
            }.getOrDefault(false)
            if (!replaced) {
                val copy = File(work, entry.name)
                output.renameTo(copy)
                MediaStorage.saveToDownloads(ctx, copy)
                AppLog.log(AppLog.Level.WARN, "No se pudo reemplazar ${entry.name}; se guardó una copia con las etiquetas nuevas.")
            }
            AppLog.log(AppLog.Level.OK, "Etiquetas guardadas: ${entry.name}")
            return null
        } catch (ex: Exception) {
            AppLog.log(AppLog.Level.ERROR, "Etiquetas: ${ex.message}")
            return "No se pudieron guardar las etiquetas."
        } finally {
            work.deleteRecursively()
        }
    }
}
