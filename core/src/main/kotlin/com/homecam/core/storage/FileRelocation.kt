package com.homecam.core.storage

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/** Copies [from] to [to] and returns only once the bytes are on the disk, never leaving half a file at [to]. */
fun copyDurably(from: File, to: File) {
    to.parentFile?.mkdirs()
    val part = File(to.path + ".part")
    try {
        FileInputStream(from).use { input ->
            FileOutputStream(part).use { output ->
                input.copyTo(output, COPY_BUFFER)
                output.fd.sync()
            }
        }
        check(part.renameTo(to)) { "could not name ${to.name}" }
    } finally {
        part.delete()
    }
}

/**
 * Moves an app's state between two directories in two halves. The caller records which side
 * is in charge between them, so a phone that dies at any point still has one complete copy.
 */
class FileRelocation(private val from: File, private val to: File, private val belongs: (String) -> Boolean) {

    fun copy() {
        listed(to).forEach { File(to, it).delete() }
        listed(from).forEach { copyDurably(File(from, it), File(to, it)) }
    }

    fun removeOriginals() = listed(from).forEach { File(from, it).delete() }

    private fun listed(root: File): List<String> =
        root.walkTopDown().filter { it.isFile }.map { it.relativeTo(root).path }.filter(belongs).toList()
}

private const val COPY_BUFFER = 1 shl 20
