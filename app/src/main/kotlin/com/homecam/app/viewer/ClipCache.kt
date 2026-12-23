package com.homecam.app.viewer

import java.io.File

/**
 * Clips fetched from a camera to be played. They are recordings of somebody's home, so they
 * are kept only as long as they save a download: the least recently played go first.
 */
class ClipCache(private val dir: File, private val maxBytes: Long = MAX_BYTES) {

    /** The id comes from the camera, so it may name a file in this directory and nothing else. */
    fun file(clipId: String): File {
        require(clipId.isNotEmpty() && clipId.all { it.isLetterOrDigit() || it in "-_" }) { "not a clip id" }
        return File(dir, "$clipId.mp4")
    }

    /** The complete clip, if it is here. [sizeBytes] is zero when the camera did not say. */
    fun hit(clipId: String, sizeBytes: Long): File? {
        val file = file(clipId)
        val complete = file.isFile && file.length() > 0 && (sizeBytes <= 0 || file.length() == sizeBytes)
        if (!complete) return null
        file.setLastModified(System.currentTimeMillis())
        return file
    }

    /** Makes room after [justFetched] arrived. Everything else may go, a download that was cut off included. */
    fun trim(justFetched: File) {
        val newestFirst = dir.listFiles().orEmpty().filter { it != justFetched }.sortedByDescending { it.lastModified() }
        var kept = justFetched.length()
        for (file in newestFirst) {
            kept += file.length()
            if (kept > maxBytes) file.delete()
        }
    }

    private companion object { const val MAX_BYTES = 1L shl 30 }
}
