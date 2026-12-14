package com.songdl.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException

/** Puts finished songs into the phone's public Music folder: Music/songdl/<subdir>/<fileName>. */
object Storage {
    const val ROOT = "songdl"

    private fun relOf(subdir: String?) = if (subdir.isNullOrBlank()) ROOT else "$ROOT/$subdir"

    /**
     * Copies [src] to Music/songdl/[subdir]/[fileName], creating the folders if they don't exist yet.
     * @return true if the file was saved, false if a file with that name was already there.
     */
    fun saveToMusic(ctx: Context, src: File, subdir: String?, fileName: String = src.name): Boolean {
        val rel = relOf(subdir)
        return if (Build.VERSION.SDK_INT >= 29) {
            saveWithMediaStore(ctx, src, rel, fileName)
        } else {
            saveLegacy(ctx, src, rel, fileName)
        }
    }

    /** Is there already a file with this name in Music/songdl/[subdir]? */
    @Suppress("DEPRECATION")
    fun exists(ctx: Context, subdir: String?, fileName: String): Boolean {
        val rel = relOf(subdir)
        if (Build.VERSION.SDK_INT < 29) {
            return File(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), rel), fileName).exists()
        }
        return inMediaStore(ctx, Environment.DIRECTORY_MUSIC + "/" + rel + "/", fileName)
    }

    private fun inMediaStore(ctx: Context, relPath: String, fileName: String): Boolean {
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        ctx.contentResolver.query(
            collection,
            arrayOf(MediaStore.Audio.Media._ID),
            MediaStore.Audio.Media.RELATIVE_PATH + "=? AND " + MediaStore.Audio.Media.DISPLAY_NAME + "=?",
            arrayOf(relPath, fileName),
            null,
        )?.use { cursor -> return cursor.moveToFirst() }
        return false
    }

    private fun mimeFor(ext: String): String {
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { if (it.startsWith("audio/")) return it }
        return when (ext) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "opus" -> "audio/ogg"
            "flac" -> "audio/flac"
            else -> "audio/mpeg"
        }
    }

    private fun saveWithMediaStore(ctx: Context, src: File, rel: String, fileName: String): Boolean {
        val resolver = ctx.contentResolver
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relPath = Environment.DIRECTORY_MUSIC + "/" + rel + "/"

        if (inMediaStore(ctx, relPath, fileName)) return false

        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Audio.Media.MIME_TYPE, mimeFor(src.extension.lowercase()))
            put(MediaStore.Audio.Media.RELATIVE_PATH, relPath)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("Couldn't create the file in your Music folder")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("Couldn't write to your Music folder")
            out.use { stream -> src.inputStream().use { input -> input.copyTo(stream) } }
            val done = ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return true
    }

    @Suppress("DEPRECATION")
    private fun saveLegacy(ctx: Context, src: File, rel: String, fileName: String): Boolean {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), rel)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("Can't create ${dir.path}. Allow storage access for songdl and try again.")
        }
        val dest = File(dir, fileName)
        if (dest.exists()) return false
        src.copyTo(dest)
        MediaScannerConnection.scanFile(ctx, arrayOf(dest.path), null, null)
        return true
    }
}
