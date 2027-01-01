package app.fgallery.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Where files are uploaded to. Every request carries a checksum, and the server refuses data that does not match it. */
interface Target : Bucket {
    /** Each answer is the ETag that the bucket gave. */
    fun put(key: String, file: File, md5: ByteArray, type: String, modified: Long): String
    fun begin(key: String, type: String, modified: Long): String
    fun part(key: String, upload: String, number: Int, file: File, start: Long, length: Long, md5: ByteArray): String
    fun finish(key: String, upload: String, etags: List<String>): String
    fun abort(key: String, upload: String)
}

/** Compares files on the phone with the ETags of the bucket. */
object Sums {
    private const val MB = 1L shl 20
    // The sizes that upload programs cut large files into.
    private val PARTS = listOf(5, 8, 10, 15, 16, 20, 25, 32, 50, 64, 100, 128).map { it * MB } + listOf(5L, 8, 10, 15, 16, 20, 25, 50, 100).map { it * 1_000_000 }

    fun parts(size: Long, part: Long) = ((size + part - 1) / part).toInt()

    fun md5(file: File, start: Long = 0, length: Long = file.length()): ByteArray = RandomAccessFile(file, "r").use { f ->
        f.seek(start)
        val sum = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(1 shl 17)
        var left = length
        while (left > 0) {
            val n = f.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) throw IOException("The file has become shorter")
            sum.update(buffer, 0, n)
            left -= n
        }
        sum.digest()
    }

    /** The ETag of a file that was uploaded in parts. */
    fun joined(parts: List<ByteArray>): String =
        S3.hex(MessageDigest.getInstance("MD5").apply { parts.forEach(::update) }.digest()) + "-" + parts.size

    /** Whether the file has the content behind this ETag. Null if that cannot be found out. */
    fun matches(file: File, etag: String): Boolean? {
        if (Engine.isPlain(etag)) return S3.hex(md5(file)) == etag
        val count = etag.substringAfterLast('-', "").toIntOrNull() ?: return null
        val size = file.length()
        for (part in PARTS) if (parts(size, part) == count) {
            if (joined((0 until count).map { md5(file, it * part, minOf(part, size - it * part)) }) == etag) return true
        }
        return null
    }
}

/**
 * Uploads one file at a time. Large ones go in parts, and [state] remembers the finished parts, so that the next try goes
 * on from there. A file counts as uploaded only after the bucket was asked for its size and checksum.
 */
class Uploader(private val bucket: Target, private val state: File, private val part: Long = 16L shl 20) {
    /** Not a failure: there is no time or no Wi-Fi any more. */
    class Stopped : IOException("Stopped")

    fun isLarge(size: Long) = size > part

    /** The path that a large upload has begun for. */
    fun begun(): String? = load()?.getString("path")

    /** The ETag of the uploaded file, or null if the file changed or went away meanwhile. */
    fun send(path: String, file: File, type: String, stop: () -> Boolean = { false }, sent: (Long) -> Unit = {}): String? {
        val size = file.length()
        val time = file.lastModified()
        fun same() = file.isFile && file.length() == size && file.lastModified() == time
        if (size == 0L || !same()) return null
        val etag = try {
            if (isLarge(size)) large(path, file, size, time, type, ::same, stop, sent) ?: return null
            else {
                val md5 = Sums.md5(file, 0, size)
                check(bucket.put(path, file, md5, type, time), S3.hex(md5), null)
                sent(size)
                null to S3.hex(md5)
            }
        } catch (e: IOException) {
            if (!same() && e !is Stopped) return null
            throw e
        }
        val there = bucket.head(path) ?: throw IOException("The bucket does not have the file")
        if (there.size != size) throw IOException("The bucket has another size")
        check(there.etag, etag.second, etag.first)
        state.takeIf { isLarge(size) }?.delete()
        return there.etag
    }

    /** An MD5 must be that of the whole file, an ETag of parts that of the parts. */
    private fun check(got: String, whole: String?, parts: String?) {
        val wanted = if (Engine.isPlain(got)) whole else if ('-' in got) parts else null
        if (wanted != null && got != wanted) throw IOException("The bucket has another checksum")
    }

    private fun large(path: String, file: File, size: Long, time: Long, type: String, same: () -> Boolean, stop: () -> Boolean, sent: (Long) -> Unit): Pair<String, String?>? {
        var s = load()
        if (s != null && (s.getString("path") != path || s.getLong("size") != size || s.getLong("time") != time || s.getLong("part") != part)) {
            abandon()
            s = null
        }
        if (s == null) {
            s = JSONObject().put("path", path).put("size", size).put("time", time).put("part", part).put("id", bucket.begin(path, type, time)).put("sums", JSONArray()).put("etags", JSONArray())
            save(s)
        }
        val id = s.getString("id")
        val sums = s.getJSONArray("sums")
        val etags = s.getJSONArray("etags")
        sent(sums.length() * part)
        val count = Sums.parts(size, part)
        try {
            for (i in sums.length() until count) {
                if (stop()) throw Stopped()
                if (!same()) { abandon(); return null }
                val length = minOf(part, size - i * part)
                val md5 = Sums.md5(file, i * part, length)
                val etag = bucket.part(path, id, i + 1, file, i * part, length, md5)
                check(etag, S3.hex(md5), null)
                sums.put(S3.hex(md5))
                etags.put(etag)
                save(s)
                sent(length)
            }
            if (!same()) { abandon(); return null }
            val joined = Sums.joined((0 until count).map { bytes(sums.getString(it)) })
            check(bucket.finish(path, id, (0 until count).map { etags.getString(it) }), null, joined)
            return joined to null
        } catch (e: S3.Failed) {
            if (e.status != 404) throw e
            // The bucket does not know this upload any more. Either the last try was finished after all, or it starts again.
            val joined = if (sums.length() == count) Sums.joined((0 until count).map { bytes(sums.getString(it)) }) else null
            val there = bucket.head(path)
            if (joined != null && there != null && there.size == size && there.etag == joined) return joined to null
            state.delete()
            throw IOException("The upload starts again", e)
        }
    }

    /** Gives a begun upload up, so that its parts do not take up space in the bucket. */
    fun abandon() {
        val s = load() ?: return
        try {
            bucket.abort(s.getString("path"), s.getString("id"))
        } catch (e: S3.Failed) {
            if (e.status != 404) throw e
        }
        state.delete()
    }

    private fun load(): JSONObject? = if (!state.exists()) null else runCatching { JSONObject(state.readText()) }.getOrNull()

    private fun save(s: JSONObject) {
        val fresh = File(state.path + ".new")
        fresh.writeText(s.toString())
        Files.move(fresh.toPath(), state.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    companion object {
        private val TYPES = mapOf("jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "webp" to "image/webp", "heic" to "image/heic", "heif" to "image/heif",
            "gif" to "image/gif", "bmp" to "image/bmp", "avif" to "image/avif", "mp4" to "video/mp4", "m4v" to "video/mp4", "mov" to "video/quicktime", "mkv" to "video/x-matroska",
            "3gp" to "video/3gpp", "webm" to "video/webm", "avi" to "video/x-msvideo")
        fun type(path: String) = TYPES[path.substringAfterLast('.').lowercase()] ?: "application/octet-stream"
    }
}
