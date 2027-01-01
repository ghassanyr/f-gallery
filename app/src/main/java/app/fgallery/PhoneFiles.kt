package app.fgallery

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import app.fgallery.core.Local
import app.fgallery.core.Phone
import app.fgallery.core.TRASH
import app.fgallery.core.wall
import java.io.File
import java.io.IOException
import java.time.Instant

/** The phone's shared storage. Paths are the same as in the bucket. */
class PhoneFiles(private val app: Context) : Phone {
    /** "All files access", which moving photos between folders needs. */
    fun allowed() = Environment.isExternalStorageManager()

    fun file(path: String) = File(Environment.getExternalStorageDirectory(), path)

    override fun size(path: String) = file(path).takeIf { it.isFile }?.length()

    private fun prepare(to: String): File {
        val target = file(to)
        val folder = target.parentFile!!
        if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) throw IOException("Could not make the folder")
        if (to.startsWith(TRASH)) file(".fgallery/.nomedia").createNewFile()    // keeps other galleries out
        if (target.exists()) throw IOException("There is a file already")
        return target
    }

    override fun move(from: String, to: String) {
        if (!file(from).renameTo(prepare(to))) throw IOException("Could not move the file")
        tidy(from)
    }

    override fun copy(from: String, to: String) {
        val source = file(from)
        val target = prepare(to)
        val part = File(target.parentFile, ".fgallery-${target.name}.part")
        try {
            source.copyTo(part, overwrite = true)
            if (part.length() != source.length()) throw IOException("The copy is not complete")
            part.setLastModified(source.lastModified())
            if (!part.renameTo(target)) throw IOException("Could not save the copy")
        } finally {
            part.delete()
        }
    }

    override fun delete(path: String) {
        check(path.startsWith(TRASH)) { "Only the trash may be emptied" }
        if (!file(path).delete() && file(path).exists()) throw IOException("Could not erase the file")
        tidy(path)
    }

    /** Removes folders of the trash that are empty now. Albums stay. */
    private fun tidy(path: String) {
        var folder = path.substringBeforeLast('/')
        while (folder.startsWith(TRASH) && file(folder).delete()) folder = folder.substringBeforeLast('/')
    }

    fun trash(): List<Local> {
        val root = file(TRASH)
        if (!allowed() || !root.isDirectory) return emptyList()
        return root.walk().filter { it.isFile }.map {
            val at = wall(Instant.ofEpochMilli(it.lastModified()))
            Local(IN_TRASH, TRASH + it.relativeTo(root).invariantSeparatorsPath, it.length(), 0, at, 0, 0, 0f)
        }.toList()
    }

    /** Tells Android's library, and so every other app, about these. */
    fun announce(paths: List<String>, done: () -> Unit) {
        val visible = paths.filterNot { it.startsWith(TRASH) }.distinct()
        if (visible.isEmpty()) return done()
        val left = java.util.concurrent.atomic.AtomicInteger(visible.size)
        MediaScannerConnection.scanFile(app, visible.map { file(it).path }.toTypedArray(), null) { _, _ -> if (left.decrementAndGet() == 0) done() }
    }

    companion object { const val IN_TRASH = -1L }
}
