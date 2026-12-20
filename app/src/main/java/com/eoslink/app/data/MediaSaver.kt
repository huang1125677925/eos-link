package com.eoslink.app.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Writes downloaded camera files into the phone's shared media collections so they show up
 * in the system Gallery / Photos app. Uses MediaStore on Android 10+ (no permission needed)
 * and falls back to public directories + MediaScanner on Android 8/9.
 */
object MediaSaver {

    fun hasPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return true
        return context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    /** Thrown when the target file name or media collection cannot be created. */
    class Sink(
        val output: OutputStream,
        private val onFinish: () -> Unit,
        private val onAbort: () -> Unit,
        val location: String,
    ) {
        private var finished = false

        fun finish() {
            if (finished) return
            finished = true
            try {
                output.flush()
            } finally {
                output.close()
            }
            onFinish()
        }

        fun abort() {
            if (finished) return
            finished = true
            try {
                output.close()
            } catch (_: Exception) {
                // ignore
            }
            try {
                onAbort()
            } catch (_: Exception) {
                // ignore
            }
        }
    }

    fun createSink(context: Context, item: ContentItem): Sink {
        val mime = FileFormat.mimeTypeOf(item.name)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            createMediaStoreSink(context, item, mime)
        } else {
            createLegacySink(context, item, mime)
        }
    }

    private fun relativeDirFor(item: ContentItem): String = when (item.mediaKind) {
        MediaKind.PHOTO -> Environment.DIRECTORY_PICTURES + "/EOS Link"
        MediaKind.VIDEO -> Environment.DIRECTORY_MOVIES + "/EOS Link"
        MediaKind.AUDIO -> Environment.DIRECTORY_MUSIC + "/EOS Link"
        MediaKind.OTHER -> Environment.DIRECTORY_DOWNLOADS + "/EOS Link"
    }

    private fun collectionFor(item: ContentItem, mime: String): Uri {
        return when {
            item.mediaKind == MediaKind.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            item.mediaKind == MediaKind.AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            item.mediaKind == MediaKind.PHOTO && !FileFormat.isRaw(item.name) && mime.startsWith("image/") ->
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
    }

    private fun createMediaStoreSink(context: Context, item: ContentItem, mime: String): Sink {
        val resolver = context.contentResolver
        val relativeDir = relativeDirFor(item)
        val collection = collectionFor(item, mime)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativeDir)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("无法在系统相册中创建文件：${item.name}")
        val output = resolver.openOutputStream(uri)
        if (output == null) {
            runCatching { resolver.delete(uri, null, null) }
            throw IOException("无法打开输出文件：${item.name}")
        }
        val where = "$relativeDir/${item.name}"
        return Sink(
            output = output,
            onFinish = {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            },
            onAbort = { resolver.delete(uri, null, null) },
            location = where,
        )
    }

    @Suppress("DEPRECATION")
    private fun createLegacySink(context: Context, item: ContentItem, mime: String): Sink {
        val baseDir = when (item.mediaKind) {
            MediaKind.PHOTO -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
            MediaKind.VIDEO -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
            MediaKind.AUDIO -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
            MediaKind.OTHER -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }
        val dir = File(baseDir, "EOS Link")
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("无法创建目录：${dir.absolutePath}")
        }
        val file = uniqueFile(dir, item.name)
        val output = FileOutputStream(file)
        return Sink(
            output = output,
            onFinish = {
                MediaScannerConnection.scanFile(context.applicationContext, arrayOf(file.absolutePath), arrayOf(mime), null)
            },
            onAbort = { file.delete() },
            location = file.absolutePath,
        )
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (candidate.exists()) {
            candidate = File(dir, "${stem}_$index$ext")
            index++
        }
        return candidate
    }
}