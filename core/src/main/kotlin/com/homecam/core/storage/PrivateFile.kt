package com.homecam.core.storage

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions

/**
 * A small file only this app can read, holding either the old contents or the new. A phone
 * that loses power or is killed mid-write must not come back with half its settings.
 */
class PrivateFile(private val file: File) {

    fun readOrNull(): ByteArray? = if (file.isFile) runCatching { file.readBytes() }.getOrNull() else null

    fun write(bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val next = File(file.path + ".new")
        FileOutputStream(next).use {
            Files.setPosixFilePermissions(next.toPath(), OWNER_ONLY)
            it.write(bytes)
            it.fd.sync()
        }
        Files.move(next.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private companion object { val OWNER_ONLY = PosixFilePermissions.fromString("rw-------") }
}
