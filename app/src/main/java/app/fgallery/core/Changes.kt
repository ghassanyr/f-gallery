package app.fgallery.core

import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Deleted files wait here, on the phone and in the bucket alike: .fgallery/trash/<time of deletion>/<old path> */
const val TRASH = ".fgallery/trash/"
const val TRASH_DAYS = 30L

fun trashTime(path: String): Long? = if (!path.startsWith(TRASH)) null else path.substring(TRASH.length).substringBefore('/').toLongOrNull()
fun trashedFrom(path: String) = path.substring(TRASH.length).substringAfter('/')

/**
 * One file goes from one path to another, the same on the phone and in the bucket. [to] is null to erase it, which is
 * only possible inside the trash. The sizes are what the user saw, null for a side that did not have the file. The bucket
 * is asked even then: another app may have uploaded the file a moment ago, and it would come back after a delete.
 */
data class Op(
    val id: Long, val from: String, val to: String?, val keep: Boolean, val localSize: Long?, val remoteSize: Long?, val etag: String,
    val localDone: Boolean = localSize == null, val started: Boolean = false, val remoteDone: Boolean = false,
) {
    val finished get() = localDone && remoteDone
}

/** Changes that are not finished. Each step is on disk before the next one begins, so they go on after a crash. */
class Journal(private val file: File) : Closeable {
    private val ops = LinkedHashMap<Long, Op>()
    private var last = 0L
    private val out: FileOutputStream

    init {
        if (file.exists()) for (line in file.readLines()) try {
            val o = JSONObject(line)
            val id = o.getLong("id")
            last = maxOf(last, id)
            when (val step = o.optString("step")) {
                "" -> ops[id] = Op(id, o.getString("from"), if (o.has("to")) o.getString("to") else null, o.getBoolean("keep"),
                    if (o.has("local")) o.getLong("local") else null, if (o.has("remote")) o.getLong("remote") else null, o.getString("etag"))
                else -> ops[id]?.let { apply(it, step) }
            }
        } catch (_: JSONException) {
            // The line that was being written when the phone stopped. What it describes had not begun.
        }
        // Starts again with what is open. The old file stays until the new one is complete.
        val fresh = File(file.path + ".new")
        FileOutputStream(fresh).use { o ->
            for (op in ops.values) o.write(lines(op).toByteArray())
            o.fd.sync()
        }
        java.nio.file.Files.move(fresh.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        out = FileOutputStream(file, true)
    }

    private fun lines(op: Op) = JSONObject().put("id", op.id).put("from", op.from).putOpt("to", op.to).put("keep", op.keep)
        .putOpt("local", op.localSize).putOpt("remote", op.remoteSize).put("etag", op.etag).toString() + "\n" +
        listOfNotNull("local".takeIf { op.localDone && op.localSize != null }, "started".takeIf { op.started }, "remote".takeIf { op.remoteDone })
            .joinToString("") { stepLine(op.id, it) }

    private fun stepLine(id: Long, step: String) = JSONObject().put("id", id).put("step", step).toString() + "\n"

    private fun apply(op: Op, step: String) {
        val now = when (step) {
            "local" -> op.copy(localDone = true)
            "started" -> op.copy(started = true)
            "remote" -> op.copy(remoteDone = true)
            else -> null
        }
        if (now == null || now.finished) ops.remove(op.id) else ops[op.id] = now
    }

    private fun write(text: String) {
        out.write(text.toByteArray())
        out.fd.sync()
    }

    @Synchronized fun pending() = ops.values.toList()
    @Synchronized fun find(id: Long) = ops[id]

    /** Gives each change its number and keeps it. */
    @Synchronized fun add(some: List<Op>): List<Op> {
        val numbered = some.map { it.copy(id = ++last) }
        write(numbered.joinToString("") { lines(it) })
        numbered.forEach { ops[it.id] = it }
        return numbered
    }

    private fun step(id: Long, step: String) {
        val op = ops[id] ?: return
        write(stepLine(id, step))
        apply(op, step)
    }

    @Synchronized fun localDone(id: Long) = step(id, "local")
    @Synchronized fun started(id: Long) = step(id, "started")
    @Synchronized fun remoteDone(id: Long) = step(id, "remote")
    /** Gives a change up. Whatever it had not done yet stays as it was. */
    @Synchronized fun drop(id: Long) = step(id, "end")
    override fun close() = out.close()
}

/** The phone's storage. Every function is complete or has not happened. */
interface Phone {
    fun size(path: String): Long?
    fun move(from: String, to: String)
    fun copy(from: String, to: String)
    fun delete(path: String)
}

interface Bucket {
    class Head(val size: Long, val etag: String)
    fun head(key: String): Head?
    fun copy(from: String, to: String)
    fun delete(key: String)
}

/** Carries out changes. An IOException means "try again later"; a [Problem] means that the files are not as expected. */
class Engine(private val journal: Journal) {
    enum class Problem { CHANGED, TAKEN }

    /** The phone's part. Null if all is well. */
    fun local(op: Op, phone: Phone): Problem? {
        if (op.localDone) return null
        val problem = localSteps(op, phone)
        if (problem == null) journal.localDone(op.id) else journal.drop(op.id)
        return problem
    }

    private fun localSteps(op: Op, phone: Phone): Problem? {
        val here = phone.size(op.from)
        if (op.to == null) {
            guard(op)
            if (here != null) phone.delete(op.from)
            return null
        }
        val there = phone.size(op.to)
        return when {
            here == null -> null    // done before a crash, or removed by another app
            here != op.localSize -> Problem.CHANGED
            there != null -> if (op.keep && there == here) null else Problem.TAKEN
            else -> { if (op.keep) phone.copy(op.from, op.to) else phone.move(op.from, op.to); null }
        }
    }

    /** The bucket's part: copy, check the copy, and only then delete the old file. */
    fun remote(op: Op, bucket: Bucket): Problem? {
        if (op.remoteDone) return null
        val problem = remoteSteps(op, bucket)
        if (problem == null) journal.remoteDone(op.id) else journal.drop(op.id)
        return problem
    }

    private fun remoteSteps(op: Op, bucket: Bucket): Problem? {
        val here = bucket.head(op.from) ?: return null  // done before a crash, or deleted elsewhere
        if (op.to == null) {
            guard(op)
            bucket.delete(op.from)
            return null
        }
        // Uploaded since, but not this file: nobody asked to change it.
        if (op.remoteSize == null && here.size != op.localSize) return null
        if (op.remoteSize != null && here.size != op.remoteSize || differ(here.etag, op.etag)) return Problem.CHANGED
        val there = bucket.head(op.to)
        val same = there != null && there.size == here.size && isPlain(there.etag) && there.etag == here.etag
        if (!same) {
            if (there != null && !op.started) return Problem.TAKEN
            // From here on, a file at the target is our own unfinished copy.
            journal.started(op.id)
            bucket.copy(op.from, op.to)
            val made = bucket.head(op.to)
            if (made == null || made.size != here.size || differ(made.etag, here.etag)) throw IOException("The copy in the bucket is not complete")
        }
        if (!op.keep) bucket.delete(op.from)
        return null
    }

    private fun guard(op: Op) = check(op.from.startsWith(TRASH)) { "Only the trash may be emptied" }

    companion object {
        /** An MD5 of the content. Files that were uploaded in parts have another kind of ETag, which a copy may change. */
        fun isPlain(etag: String) = etag.length == 32
        private fun differ(a: String, b: String) = isPlain(a) && isPlain(b) && a != b

        /** Groups that can run side by side: no two changes in a group touch the same path. */
        fun batches(ops: List<Op>): List<List<Op>> {
            val all = ArrayList<List<Op>>()
            var now = ArrayList<Op>()
            val used = HashSet<String>()
            for (op in ops) {
                val paths = listOfNotNull(op.from, op.to)
                if (paths.any { it in used }) {
                    all += now
                    now = ArrayList()
                    used.clear()
                }
                now += op
                used += paths
            }
            if (now.isNotEmpty()) all += now
            return all
        }

        /** The changes that can go on while files at [busy] are being uploaded. What builds on a waiting change waits too. */
        fun free(ops: List<Op>, busy: Set<String>): List<Op> {
            if (busy.isEmpty()) return ops
            val closed = HashSet(busy)
            return ops.filter { op ->
                val paths = listOfNotNull(op.from, op.to)
                paths.none { it in closed }.also { if (!it) closed += paths }
            }
        }

        /** What the bucket holds once these changes are done. Changes that are in the list already make no difference. */
        fun after(remotes: List<Remote>, ops: List<Op>): List<Remote> {
            if (ops.all { it.remoteDone }) return remotes
            val files = LinkedHashMap<String, Remote>(remotes.size * 2)
            remotes.forEach { files[it.path] = it }
            for (op in ops) if (!op.remoteDone) {
                val r = files[op.from] ?: continue
                if (op.to != null) files[op.to] = Remote(op.to, r.size, r.etag, r.modified, r.about)
                if (!op.keep) files.remove(op.from)
            }
            return files.values.toList()
        }
    }
}

/** Turns what the user wants into changes. [locals] are the phone's files with their sizes, trash included. */
class Planner(private val locals: Map<String, Long>, remotes: List<Remote>, private val now: Long) {
    private val remotes = remotes.associateBy { it.path }
    private val taken = HashSet<String>().apply {
        locals.keys.mapTo(this) { it.lowercase() }
        remotes.mapTo(this) { it.path.lowercase() }
    }

    private fun op(from: String, to: String?, keep: Boolean = false): Op {
        val r = remotes[from]
        return Op(0, from, to, keep, locals[from], r?.size, r?.etag ?: "")
    }

    /** This path, or with a number if there is a file already. */
    private fun free(path: String): String {
        val folder = path.substringBeforeLast('/', "").let { if (it == "") "" else "$it/" }
        val name = path.substringAfterLast('/')
        val stem = name.substringBeforeLast('.')
        val ending = name.substring(stem.length)
        var result = path
        var n = 1
        while (!taken.add(result.lowercase())) result = "$folder$stem (${++n})$ending"
        return result
    }

    /** The name for an edited copy, beside the file at [path]. */
    fun edited(path: String, ending: String): String {
        val name = path.substringAfterLast('/')
        val stem = (if ('.' in name) name.substringBeforeLast('.') else name).replace(Regex("_edited( \\(\\d+\\))?$"), "")
        return free(path.substring(0, path.length - name.length) + stem + "_edited." + ending)
    }

    fun trash(paths: List<String>) = paths.distinct().map { op(it, "$TRASH$now/$it") }
    fun restore(paths: List<String>) = paths.distinct().map { op(it, free(trashedFrom(it))) }
    fun erase(paths: List<String>) = paths.distinct().map { op(it, null) }
    fun put(paths: List<String>, album: String, keep: Boolean) = paths.distinct().filter { it.substringBeforeLast('/', "") != album || keep }
        .map { op(it, free((if (album == "") "" else "$album/") + it.substringAfterLast('/')), keep) }

    /** What has been in the trash for long enough. */
    fun expired() = (locals.keys + remotes.keys).filter { p ->
        val at = trashTime(p)
        at != null && at > 1_700_000_000_000 && now - at > TRASH_DAYS * 86_400_000
    }
}
