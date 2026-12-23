package com.homecam.app.viewer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * A user-initiated export of one clip to the phone's own gallery. Clips
 * otherwise live app-private and only ever reach the cache for playback; this is the one
 * place bytes leave that boundary, and only when the user asks.
 *
 * The file is copied verbatim, so the detections muxed into it travel with it — the
 * exported clip stays self-describing, boxes and all, with no sidecar. The camera has
 * already logged the underlying download as a clip view, which is what the export is.
 */
object ClipExport {

    /** Null when the gallery did not take it, in which case nothing is left there. */
    suspend fun toGallery(context: Context, clip: File, displayName: String): Uri? =
        save(context, VIDEOS, "video/mp4", Environment.DIRECTORY_MOVIES, displayName) { out ->
            clip.inputStream().use { it.copyTo(out) }
        }

    suspend fun imageToGallery(context: Context, jpeg: ByteArray, displayName: String): Uri? =
        save(context, IMAGES, "image/jpeg", Environment.DIRECTORY_PICTURES, displayName) { it.write(jpeg) }

    private suspend fun save(
        context: Context,
        collection: Uri,
        mimeType: String,
        directory: String,
        displayName: String,
        write: (OutputStream) -> Unit,
    ): Uri? = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$directory/homecam")
            }
        }
        var uri: Uri? = null
        try {
            uri = resolver.insert(collection, values) ?: throw IOException("the gallery refused a new entry")
            val out = resolver.openOutputStream(uri) ?: throw IOException("the gallery entry cannot be written")
            out.use(write)
            uri
        } catch (e: Exception) {
            uri?.let { runCatching { resolver.delete(it, null, null) } }
            if (e is CancellationException) throw e
            Log.w(TAG, "could not save $displayName", e)
            null
        }
    }

    private const val TAG = "ClipExport"

    private val VIDEOS: Uri
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

    private val IMAGES: Uri
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
}
