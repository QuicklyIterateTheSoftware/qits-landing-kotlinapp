package eu.wohlben.qits.landing.enroll

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * Replaces a file so that a crash, a dead battery too, leaves the old text or the new one. A rename alone does
 * not do that: it can reach the disk before the bytes do, and then the file is empty.
 */
class SafeFiles(private val sync: (FileOutputStream) -> Unit = { it.fd.sync() }) {
    fun write(target: File, text: String) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp")
        try {
            FileOutputStream(temp).use {
                it.write(text.toByteArray(Charsets.UTF_8))
                sync(it)
            }
            check(temp.renameTo(target)) { "cannot write ${target.name}" }
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
        try {
            // The rename itself. Without it the old file may come back, which is a whole one.
            FileChannel.open(target.absoluteFile.parentFile!!.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (e: Exception) {
            // Not every file system lets a directory be synced.
        }
    }
}
