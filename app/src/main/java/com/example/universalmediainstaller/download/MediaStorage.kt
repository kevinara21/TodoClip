package com.example.universalmediainstaller.download

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.example.universalmediainstaller.core.AppSettings
import com.example.universalmediainstaller.util.FormatHelper
import java.io.File

/** Saves finished files to Downloads/TodoClip and lists them for the library. */
object MediaStorage {
    const val FOLDER = "TodoClip"
    /** Where files went before the app was renamed; they stay there and in the library. */
    private const val OLD_FOLDER = "UniversalMediaDownloader"
    private val RELATIVE_PATH = Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER

    data class SavedFile(val uri: Uri, val name: String, val mime: String)

    data class LibraryEntry(
        val uri: Uri,
        val name: String,
        val mime: String,
        val size: Long,
        val dateAddedMs: Long
    ) {
        val isAudio get() = mime.startsWith("audio/")
        val isVideo get() = mime.startsWith("video/")
    }

    /** Subfolder used when "organize by type" is on. */
    private fun subfolderFor(mime: String) = when {
        mime == "image/gif" -> "GIF"
        mime.startsWith("audio/") -> "Música"
        mime.startsWith("video/") -> "Videos"
        mime.startsWith("image/") -> "Imágenes"
        mime == "application/pdf" -> "PDF"
        else -> "Otros"
    }

    /** Copies [file] into the public Downloads folder and deletes the temporary copy. */
    fun saveToDownloads(context: Context, file: File): SavedFile {
        val mime = FormatHelper.mimeTypeFor(file.name)
        val sub = if (AppSettings.organizeFolders(context)) subfolderFor(mime) else null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveWithMediaStore(context, file, mime, sub)
        } else {
            saveLegacy(context, file, mime, sub)
        }.also { file.delete() }
    }

    private fun saveWithMediaStore(context: Context, file: File, mime: String, sub: String?): SavedFile {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, if (sub != null) "$RELATIVE_PATH/$sub" else RELATIVE_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("No se pudo crear el archivo en Descargas")
        try {
            resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: throw IllegalStateException("No se pudo escribir en Descargas")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        // MediaStore may rename on collision ("name (1).mp4"); read back the real name.
        val realName = resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: file.name
        return SavedFile(uri, realName, mime)
    }

    @Suppress("DEPRECATION")
    private fun legacyDir(name: String = FOLDER): File =
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name)

    private fun legacyFiles() = listOf(FOLDER, OLD_FOLDER).flatMap { legacyDir(it).walkTopDown().filter { f -> f.isFile } }

    private fun saveLegacy(context: Context, file: File, mime: String, sub: String?): SavedFile {
        val dir = (if (sub != null) File(legacyDir(), sub) else legacyDir()).apply { mkdirs() }
        var target = File(dir, file.name)
        var n = 1
        while (target.exists()) {
            target = File(dir, "${file.nameWithoutExtension} ($n).${file.extension}")
            n++
        }
        file.copyTo(target)
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mime), null)
        return SavedFile(legacyUri(context, target), target.name, mime)
    }

    private fun legacyUri(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)

    /** Files this app saved, newest first. */
    fun listLibrary(context: Context): List<LibraryEntry> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) listWithMediaStore(context) else listLegacy(context)

    private fun listWithMediaStore(context: Context): List<LibraryEntry> {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED
        )
        val result = mutableListOf<LibraryEntry>()
        context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            List(4) { "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?" }.joinToString(" OR "),
            // With and without a subfolder; the path always ends in "/".
            listOf(FOLDER, OLD_FOLDER).map { Environment.DIRECTORY_DOWNLOADS + "/" + it }.flatMap { listOf("$it/", "$it/%") }.toTypedArray(),
            "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val name = c.getString(1) ?: continue
                result += LibraryEntry(
                    uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id),
                    name = name,
                    mime = c.getString(2) ?: FormatHelper.mimeTypeFor(name),
                    size = c.getLong(3),
                    dateAddedMs = c.getLong(4) * 1000
                )
            }
        }
        return result
    }

    private fun listLegacy(context: Context): List<LibraryEntry> =
        legacyFiles()
            .sortedByDescending { it.lastModified() }
            .map {
                LibraryEntry(legacyUri(context, it), it.name, FormatHelper.mimeTypeFor(it.name), it.length(), it.lastModified())
            }

    /** Returns true if the file was deleted. */
    fun delete(context: Context, entry: LibraryEntry): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            context.contentResolver.delete(entry.uri, null, null) > 0
        } else {
            legacyFiles().firstOrNull { legacyUri(context, it) == entry.uri }?.delete() ?: false
        }
}
