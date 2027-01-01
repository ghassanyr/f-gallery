package app.fgallery

import android.app.ActivityManager
import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ThumbnailUtils
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import app.fgallery.core.Photo
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/** Decoded thumbnails. Views say which ones they need now, and are told when one arrives. */
class Thumbs(private val app: Context, private val store: Store, private val phone: PhoneFiles) {
    class Pic(val bitmap: Bitmap, val at: Long)
    private class Want(val photo: Photo, val small: Boolean) { val id = id(photo, small) }

    private val budget = ActivityManager.MemoryInfo().also { app.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.totalMem / 48
    private val memory = object : LruCache<String, Pic>(budget.coerceIn(48L shl 20, 128L shl 20).toInt()) {
        override fun sizeOf(key: String, value: Pic) = value.bitmap.allocationByteCount
    }
    private val lock = Object()
    private val wanted = HashMap<Any, List<Want>>()
    private val busy = HashSet<String>()
    private val failed = HashSet<Photo>()    // the object, as a newer one may know where its thumbnail is
    private val files = ConcurrentHashMap<String, FileChannel>()
    val listeners = CopyOnWriteArraySet<() -> Unit>()

    init {
        repeat(4) { n ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND + Process.THREAD_PRIORITY_MORE_FAVORABLE * 2)
                work()
            }, "thumbs-$n").apply { isDaemon = true }.start()
        }
    }

    /** The thumbnail in this size, or whichever size is there. */
    fun get(photo: Photo, small: Boolean = false): Pic? = memory.get(id(photo, small)) ?: memory.get(id(photo, !small))
    fun has(photo: Photo, small: Boolean) = memory.get(id(photo, small)) != null

    /** Replaces what [owner] is waiting for, most urgent first. */
    fun want(owner: Any, photos: List<Photo>, small: Boolean = false) = synchronized(lock) {
        wanted[owner] = photos.map { Want(it, small) }
        lock.notifyAll()
    }

    fun forget(owner: Any) {
        synchronized(lock) { wanted.remove(owner) }
    }

    /** New thumbnails may have arrived on disk. */
    fun retry() = synchronized(lock) {
        failed.clear()
        lock.notifyAll()
    }

    private fun take(): Want = synchronized(lock) {
        while (true) {
            for (list in wanted.values) for (w in list) {
                if (w.id !in busy && w.photo !in failed && memory.get(w.id) == null) {
                    busy += w.id
                    return w
                }
            }
            lock.wait()
        }
        @Suppress("UNREACHABLE_CODE") error("")
    }

    private fun work() {
        while (true) {
            val w = take()
            val bitmap = runCatching { load(w.photo, w.small) }.getOrNull()
            if (bitmap != null) memory.put(w.id, Pic(bitmap, SystemClock.uptimeMillis()))
            synchronized(lock) {
                busy -= w.id
                if (bitmap == null) failed += w.photo
            }
            if (bitmap != null) listeners.forEach { it() }
        }
    }

    private fun load(photo: Photo, small: Boolean): Bitmap? {
        photo.about?.thumb?.let { t ->
            val file = File(store.files, t.file)
            val channel = files[t.file] ?: if (file.exists()) FileInputStream(file).channel.also { files[t.file] = it } else null
            if (channel != null) {
                val data = ByteBuffer.allocate(t.length)
                while (data.hasRemaining() && channel.read(data, t.start + data.position().toLong()) > 0) Unit
                // A hardware bitmap is sent to the graphics chip here, not while drawing.
                val options = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.HARDWARE
                    if (small) inSampleSize = 2
                }
                BitmapFactory.decodeByteArray(data.array(), 0, t.length, options)?.let { return it }
            }
        }
        val local = photo.local ?: return null
        val side = if (small) 256 else 512
        val soft = if (local.id == PhoneFiles.IN_TRASH) {
            val file = phone.file(local.path)
            if (photo.video) ThumbnailUtils.createVideoThumbnail(file, Size(side, side), null) else ThumbnailUtils.createImageThumbnail(file, Size(side, side), null)
        } else app.contentResolver.loadThumbnail(ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), local.id), Size(side, side), null)
        return soft.copy(Bitmap.Config.HARDWARE, false) ?: soft
    }

    private companion object {
        fun id(photo: Photo, small: Boolean) = if (small) "s" + photo.key else photo.key
    }
}
