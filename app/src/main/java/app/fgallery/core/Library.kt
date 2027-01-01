package app.fgallery.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

// Times are "wall clock" seconds: what a clock on the wall showed, counted as if that were UTC.

fun wall(at: Instant): Long = at.atZone(ZoneId.systemDefault()).toLocalDateTime().toEpochSecond(ZoneOffset.UTC)
fun wallDate(seconds: Long): LocalDateTime = LocalDateTime.ofEpochSecond(seconds, 0, ZoneOffset.UTC)

/** Where a thumbnail lies: a pack made by tools/index.py, or a single file made on the phone. */
class Thumb(val file: String, val start: Int, val length: Int)

/** What the index knows about a file's content. [broken] files have no picture. */
class About(val taken: Long, val guessed: Boolean, val w: Int, val h: Int, val seconds: Float, val color: Int, val thumb: Thumb?, val broken: Boolean)

class Remote(val path: String, val size: Long, val etag: String, val modified: Long, val about: About?)

/** [taken] is what Android believes, 0 if unknown. [sum] is the ETag that this content has in the bucket, if it was compared. */
class Local(val id: Long, val path: String, val size: Long, val taken: Long, val modified: Long, val w: Int, val h: Int, val seconds: Float, val sum: String? = null)

/** One file, on the phone, in the bucket, or the same on both. */
class Copy(val path: String, val size: Long, val local: Local?, val remote: Remote?) {
    val album get() = path.substringBeforeLast('/', "")
    val name get() = path.substringAfterLast('/')
}

/** One picture or video, with every place it is stored in. */
class Photo(val key: String, val copies: List<Copy>, val taken: Long, val guessed: Boolean, val about: About?) {
    val first = copies.firstOrNull { it.local != null } ?: copies[0]
    val local = first.local
    val remote = copies.firstNotNullOfOrNull { it.remote }
    val video = isVideo(first.path)
    val w = about?.w ?: local?.w ?: 0
    val h = about?.h ?: local?.h ?: 0
    val seconds = about?.seconds ?: local?.seconds ?: 0f
    val color = about?.color ?: 0x808080
}

private val PHOTOS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "avif")
private val VIDEOS = setOf("mp4", "mov", "mkv", "3gp", "webm", "avi", "m4v")
private fun ending(path: String) = path.substringAfterLast('.', "").lowercase()
fun isVideo(path: String) = ending(path) in VIDEOS

/** Pictures and videos outside hidden folders. */
fun isShown(path: String) = (ending(path) in PHOTOS || ending(path) in VIDEOS) && !path.startsWith(".") && "/." !in path

private fun pathKey(path: String, size: Long) = "$size|$path"
private fun contentKey(etag: String, size: Long) = "$etag-$size"

object Library {
    /** One entry for each picture, newest first. A file with the same path and size on both sides is the same file. */
    fun merge(locals: List<Local>, remotes: List<Remote>): List<Photo> = join(locals, remotes.filter { isShown(it.path) })

    /** The same for deleted files. Their phone copies have no number in Android's library. */
    fun trash(locals: List<Local>, remotes: List<Remote>): List<Photo> = join(locals, remotes.filter { trashTime(it.path) != null })

    private fun join(locals: List<Local>, remotes: List<Remote>): List<Photo> {
        val there = HashMap<String, Remote>(remotes.size * 2)
        remotes.forEach { there[it.path] = it }
        val groups = LinkedHashMap<String, ArrayList<Copy>>((locals.size + remotes.size) * 2)
        fun add(copy: Copy) {
            val key = copy.remote?.let { contentKey(it.etag, it.size) } ?: copy.local?.sum?.let { contentKey(it, copy.size) } ?: pathKey(copy.path, copy.size)
            groups.getOrPut(key) { ArrayList(1) } += copy
        }
        for (l in locals) {
            // Another size means that it was changed on the phone: the phone's version is shown.
            val r = there.remove(l.path)?.takeIf { it.size == l.size }
            add(Copy(l.path, l.size, l, r))
        }
        for (r in remotes) if (there[r.path] === r) add(Copy(r.path, r.size, null, r))
        return groups.mapNotNull { (key, copies) -> photo(key, copies) }.sortedWith(compareByDescending<Photo> { it.taken }.thenBy { it.key })
    }

    private fun photo(key: String, copies: List<Copy>): Photo? {
        val about = copies.firstNotNullOfOrNull { it.remote?.about }
        if (about?.broken == true) return null
        if (about != null && !about.guessed) return Photo(key, copies, about.taken, false, about)
        // A date in the name is better than a time of copying, but Android's own may add the hour to it.
        val androids = copies.mapNotNull { it.local }.map { if (it.taken != 0L) it.taken else it.modified }.minOrNull()
        val named = copies.firstNotNullOfOrNull { Dates.fromName(it.name) }
        val taken = when {
            named != null && androids != null && named / 86400 == androids / 86400 -> androids
            named != null -> named
            androids != null -> minOf(androids, about?.taken ?: Long.MAX_VALUE)
            else -> about?.taken ?: copies.mapNotNull { it.remote }.minOf { it.modified }
        }
        // Android fills in "taken" only from a date inside the file.
        return Photo(key, copies, taken, named == null && copies.none { it.local != null && it.local.taken != 0L }, about)
    }

    /** Why photos are not backed up: [moved] ones have a twin with the same name and size in another folder of the bucket. */
    class Missing(val fresh: List<Photo>, val changed: List<Photo>, val moved: List<Photo>) {
        val all get() = fresh + changed + moved
    }

    fun missing(photos: List<Photo>, remotes: List<Remote>): Missing {
        val paths = remotes.mapTo(HashSet()) { it.path }
        val twins = remotes.mapTo(HashSet()) { pathKey(it.path.substringAfterLast('/'), it.size) }
        val groups = photos.filter { it.remote == null }.groupBy { p ->
            when {
                p.copies.any { it.path in paths } -> 1
                p.copies.any { pathKey(it.name, it.size) in twins } -> 2
                else -> 0
            }
        }
        return Missing(groups[0].orEmpty(), groups[1].orEmpty(), groups[2].orEmpty())
    }

    /** Joins the list of the bucket with what is known about the contents. */
    class Index private constructor(private val contents: Map<String, About>, private val paths: Map<String, About>) {
        fun find(path: String, size: Long, etag: String) = contents[contentKey(etag, size)] ?: paths[pathKey(path, size)]

        companion object {
            /** Reads index.json.gz, unpacked. The first line describes the file. */
            fun read(lines: Sequence<String>): Index {
                val contents = HashMap<String, About>()
                val paths = HashMap<String, About>()
                lines.forEachIndexed { i, line ->
                    val o = JSONObject(line)
                    if (i == 0) {
                        require(o.getInt("version") == 1) { "The index needs a newer app" }
                        return@forEachIndexed
                    }
                    val size = o.getLong("size")
                    val about = About(
                        LocalDateTime.parse(o.getString("taken")).toEpochSecond(ZoneOffset.UTC), o.getString("source") == "upload",
                        o.optInt("w"), o.optInt("h"), o.optDouble("seconds", 0.0).toFloat(), o.optString("color", "808080").toInt(16),
                        if (o.has("pack")) Thumb("packs/" + o.getString("pack"), o.getInt("start"), o.getInt("length")) else null, o.has("error"),
                    )
                    val md5 = o.optString("md5")
                    if (md5 != "") contents[contentKey(md5, size)] = about
                    paths[pathKey(o.getString("path"), size)] = about
                }
                return Index(contents, paths)
            }

            /** What an earlier list knew, such as thumbnails that were made on the phone. */
            fun of(remotes: List<Remote>): Index {
                val known = remotes.filter { it.about != null }
                return Index(known.associate { contentKey(it.etag, it.size) to it.about!! }, known.associate { pathKey(it.path, it.size) to it.about!! })
            }
        }
    }

    // A compact file of the last known bucket, because reading JSON would delay the start.
    fun save(remotes: List<Remote>, out: DataOutputStream) {
        out.writeInt(FORMAT)
        out.writeInt(remotes.size)
        for (r in remotes) {
            out.writeUTF(r.path); out.writeLong(r.size); out.writeUTF(r.etag); out.writeLong(r.modified)
            out.writeBoolean(r.about != null)
            r.about?.run {
                out.writeLong(taken); out.writeBoolean(guessed); out.writeInt(w); out.writeInt(h)
                out.writeFloat(seconds); out.writeInt(color); out.writeBoolean(broken)
                out.writeUTF(thumb?.file ?: ""); out.writeInt(thumb?.start ?: 0); out.writeInt(thumb?.length ?: 0)
            }
        }
    }

    fun load(from: DataInputStream): List<Remote> {
        if (from.readInt() != FORMAT) return emptyList()
        return List(from.readInt()) {
            Remote(from.readUTF(), from.readLong(), from.readUTF(), from.readLong(), if (!from.readBoolean()) null else {
                val taken = from.readLong(); val guessed = from.readBoolean(); val w = from.readInt(); val h = from.readInt()
                val seconds = from.readFloat(); val color = from.readInt(); val broken = from.readBoolean()
                val file = from.readUTF(); val start = from.readInt(); val length = from.readInt()
                About(taken, guessed, w, h, seconds, color, if (file == "") null else Thumb(file, start, length), broken)
            })
        }
    }

    private const val FORMAT = 1
}

object Dates {
    private val DAY = Regex("""(?<!\d)((?:19|20)\d\d)[-_.]?(\d\d)[-_.]?(\d\d)(?:[-_. T]*(?:at )?(\d\d)[-_.:]?(\d\d)[-_.:]?(\d\d)(?:\d{3})?(?!\d))?(?:-WA(\d+))?""")
    private val MILLIS = Regex("""(?<!\d)(1\d{12})(?!\d)""")

    /** The same rules as date_from_name in tools/index.py. */
    fun fromName(name: String, now: Instant = Instant.now()): Long? {
        val latest = wall(now) + 2 * 86400
        DAY.find(name)?.run {
            val n = groupValues.map { it.toIntOrNull() ?: 0 }
            try {
                val at = if (groupValues[4] != "") LocalDateTime.of(n[1], n[2], n[3], n[4], n[5], n[6])
                else LocalDateTime.of(n[1], n[2], n[3], 12, 0).plusSeconds(minOf(n[7], 9999).toLong())
                val s = at.toEpochSecond(ZoneOffset.UTC)
                if (at.year >= 1990 && s <= latest) return s
            } catch (_: DateTimeException) {
            }
        }
        return MILLIS.find(name)?.let { wall(Instant.ofEpochMilli(it.value.toLong())) }?.takeIf { it <= latest }
    }
}

/** Marked pictures. Known by place and by content, so that they survive an upload, a move or a new phone. */
class Favourites(entries: Collection<Entry> = emptyList()) {
    data class Entry(val path: String, val size: Long, val etag: String)

    private val entries = LinkedHashSet(entries)
    private val keys = HashSet<String>()

    init { rebuild() }

    private fun rebuild() {
        keys.clear()
        for (e in entries) {
            keys += pathKey(e.path, e.size)
            if (e.etag != "") keys += contentKey(e.etag, e.size)
        }
    }

    private fun matches(e: Entry, p: Photo) = p.copies.any { c ->
        e.size == c.size && (e.path == c.path || e.etag != "" && e.etag == c.remote?.etag)
    }

    operator fun contains(p: Photo) = p.key in keys || p.copies.any { pathKey(it.path, it.size) in keys }

    fun set(p: Photo, on: Boolean) {
        entries.removeAll { matches(it, p) }
        if (on) p.copies.forEach { entries += Entry(it.path, it.size, it.remote?.etag ?: "") }
        rebuild()
    }

    /** A file has moved. */
    fun carry(from: String, to: String) {
        val moved = entries.filter { it.path == from }
        if (moved.isEmpty()) return
        entries.removeAll(moved.toSet())
        moved.forEach { entries += it.copy(path = to) }
        rebuild()
    }

    fun addAll(other: Favourites): Boolean = entries.addAll(other.entries).also { rebuild() }
    val size get() = entries.size

    fun toJson(): String = JSONObject().put("version", 1).put("items", JSONArray().apply {
        entries.forEach { put(JSONObject().put("path", it.path).put("size", it.size).put("etag", it.etag)) }
    }).toString(1)

    companion object {
        fun fromJson(text: String): Favourites {
            val o = JSONObject(text)
            require(o.getInt("version") == 1) { "The favourites need a newer app" }
            val items = o.getJSONArray("items")
            return Favourites(List(items.length()) { i -> items.getJSONObject(i).run { Entry(getString("path"), getLong("size"), optString("etag")) } })
        }
    }
}

/** A folder, newest picture first. */
class Album(val path: String, val photos: List<Photo>) {
    val name get() = path.substringAfterLast('/')

    companion object {
        /** All folders, the one with the newest picture first. */
        fun of(photos: List<Photo>): List<Album> {
            val found = LinkedHashMap<String, ArrayList<Photo>>()
            for (p in photos) for (folder in p.copies.mapTo(LinkedHashSet(1)) { it.album }) found.getOrPut(folder) { ArrayList() } += p
            return found.map { (path, some) -> Album(path, some) }
        }
    }
}
