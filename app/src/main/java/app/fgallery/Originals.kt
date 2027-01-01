package app.fgallery

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import app.fgallery.core.Photo
import app.fgallery.core.S3
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Original files from the bucket, kept until they take up too much space. The oldest go first. */
class Originals(private val app: Context, private val store: Store) {
    private val locks = ConcurrentHashMap<String, Any>()

    fun uri(photo: Photo): Uri? = photo.local?.let {
        if (it.id == PhoneFiles.IN_TRASH) Uri.fromFile(PhoneFiles(app).file(it.path))
        else ContentUris.withAppendedId(if (photo.video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, it.id)
    }

    private fun place(photo: Photo): File {
        val sum = MessageDigest.getInstance("SHA-1").digest(photo.key.toByteArray())
        return File(store.originals, S3.hex(sum) + "." + photo.first.name.substringAfterLast('.').lowercase())
    }

    fun cached(photo: Photo): File? = place(photo).takeIf { it.exists() }

    /** Waits for the download if it is not there yet. */
    fun file(photo: Photo, progress: (Long) -> Unit = {}): File {
        val target = place(photo)
        synchronized(locks.getOrPut(target.name) { Any() }) {
            if (!target.exists()) {
                val remote = photo.remote ?: throw IOException("not in the bucket")
                val s3 = store.s3() ?: throw IOException("not connected")
                store.originals.mkdirs()    // Android may empty the cache at any time
                s3.download(remote.path, remote.size, target, progress)
                trim(target)
            }
            target.setLastModified(System.currentTimeMillis())
        }
        return target
    }

    fun size() = store.originals.listFiles()?.sumOf { it.length() } ?: 0

    fun trim(keep: File? = null) {
        val files = store.originals.listFiles()?.sortedBy { it.lastModified() } ?: return
        var size = files.sumOf { it.length() }
        for (f in files) {
            if (size <= store.cacheGb * 1_000_000_000L) return
            if (f == keep || f.name.startsWith("part")) continue
            size -= f.length()
            f.delete()
        }
    }

    /** An address that another app may read. */
    fun shareable(photo: Photo): Uri = uri(photo) ?: Uri.Builder().scheme("content").authority(app.packageName + ".share")
        .appendPath(file(photo).name).appendPath(photo.first.name).build()
}

/** Hands a downloaded original to the app that the user shares it with, under its own name. */
class ShareProvider : ContentProvider() {
    private fun file(uri: Uri): File {
        val name = uri.pathSegments[0]
        if ('/' in name || name.startsWith(".")) throw FileNotFoundException()
        return File(Store.get(context!!).originals, name)
    }

    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read only")
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun getType(uri: Uri) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(uri.lastPathSegment!!.substringAfterLast('.').lowercase()) ?: "application/octet-stream"
    override fun query(uri: Uri, columns: Array<String>?, s: String?, a: Array<String>?, o: String?) =
        MatrixCursor(columns ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            addRow(columnNames.map { when (it) { OpenableColumns.DISPLAY_NAME -> uri.lastPathSegment; OpenableColumns.SIZE -> file(uri).length(); else -> null } })
        }
    override fun insert(uri: Uri, v: ContentValues?) = null
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
}
