package app.fgallery

import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import app.fgallery.core.About
import app.fgallery.core.Dates
import app.fgallery.core.Favourites
import app.fgallery.core.Library
import app.fgallery.core.Local
import app.fgallery.core.Photo
import app.fgallery.core.Remote
import app.fgallery.core.S3
import app.fgallery.core.Thumb
import app.fgallery.core.isShown
import app.fgallery.core.isVideo
import app.fgallery.core.wall
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

/** The merged library and the work that keeps it up to date. Nothing here changes or deletes a photo. */
class Gallery private constructor(private val app: Context) {
    enum class Step { NEVER, LISTING, INDEX, PACKS, MAKING, OK, FAILED, WIFI }
    class Status(val step: Step, val done: Int = 0, val total: Int = 0, val problem: String = "")

    val store = Store.get(app)
    val thumbs = Thumbs(app, store)
    private val main = Handler(Looper.getMainLooper())
    private val disk = Executors.newSingleThreadExecutor()
    private val network = Executors.newSingleThreadExecutor()
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)

    /** Null while loading. Read and written on the main thread, like the two below. */
    var photos: List<Photo>? = null
        private set
    var missing = Library.Missing(emptyList(), emptyList(), emptyList())
        private set
    var status = Status(if (store.synced == 0L) Step.NEVER else Step.OK)
        private set
    var onChange: (() -> Unit)? = null
    var onStatus: (() -> Unit)? = null

    private var remotes: List<Remote>? = null   // on the disk thread
    private var syncing = false
    @Volatile private var mobileAllowed = false

    init {
        app.contentResolver.registerContentObserver(MediaStore.Files.getContentUri("external"), true, object : ContentObserver(main) {
            override fun onChange(self: Boolean) {
                main.removeCallbacks(reload)
                main.postDelayed(reload, 800)
            }
        })
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(n: Network, c: NetworkCapabilities) {
                if (isFree(c)) main.post { if (status.step == Step.WIFI) sync() }
            }
        })
    }

    private val reload = Runnable { refresh() }

    fun mayRead() = (if (Build.VERSION.SDK_INT >= 33) listOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
    else listOf("android.permission.READ_EXTERNAL_STORAGE")).any { app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /** Wi-Fi counts even when Android calls it metered, as it does for every connection through a VPN. */
    private fun isFree(c: NetworkCapabilities) = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
        c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)

    fun onWifi() = connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.let(::isFree) == true

    /** Tries a connection without saving it. Answers on the main thread with a text for the user. */
    fun test(s3: S3, answer: (String) -> Unit) {
        kotlin.concurrent.thread {  // not behind a sync that may be running
            val text = runCatching {
                s3.check()
                app.getString(if (s3.find("$HOME/", "index.json.gz") != null) R.string.test_ok else R.string.test_no_index)
            }.getOrElse { app.getString(R.string.test_failed, explain(it)) }
            main.post { answer(text) }
        }
    }

    /** Reads the phone again and merges it with the last known bucket. */
    fun refresh() = disk.execute {
        val begun = System.nanoTime()
        val known = remotes ?: store.loadBucket().also { remotes = it }
        val merged = Library.merge(if (mayRead()) readPhone() else emptyList(), known)
        val gaps = Library.missing(merged, known)
        Log.i("fgallery", "merged ${merged.size} in ${(System.nanoTime() - begun) / 1_000_000} ms")
        main.post {
            photos = merged
            missing = gaps
            thumbs.retry()
            onChange?.invoke()
        }
    }

    private fun readPhone(): List<Local> {
        val c = MediaStore.Files.FileColumns._ID to MediaStore.MediaColumns.RELATIVE_PATH
        val columns = arrayOf(c.first, c.second, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.DURATION,
            MediaStore.MediaColumns.ORIENTATION)
        val found = ArrayList<Local>()
        val type = MediaStore.Files.FileColumns.MEDIA_TYPE
        app.contentResolver.query(MediaStore.Files.getContentUri("external"), columns,
            "$type IN (${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE}, ${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO})", null, null)?.use { q ->
            while (q.moveToNext()) {
                val path = (q.getString(1) ?: "") + (q.getString(2) ?: continue)
                if (!isShown(path) || q.getLong(3) == 0L) continue
                val turned = q.getInt(9) % 180 != 0
                val w = q.getInt(6)
                val h = q.getInt(7)
                found += Local(q.getLong(0), path, q.getLong(3), if (q.isNull(4)) 0 else wall(Instant.ofEpochMilli(q.getLong(4))),
                    wall(Instant.ofEpochSecond(q.getLong(5))), if (turned) h else w, if (turned) w else h, q.getLong(8) / 1000f)
            }
        }
        return found
    }

    // ------------------------------------------------------------ bucket

    fun allowMobile() {
        mobileAllowed = true
        sync()
    }

    /** Called when the app opens: at most once a minute. */
    fun syncIfOld() {
        if (System.currentTimeMillis() - store.synced > 60_000) sync()
    }

    fun sync() {
        if (syncing || store.s3() == null) return
        if (!onWifi() && !mobileAllowed) return tell(Status(Step.WIFI))
        syncing = true
        tell(Status(Step.LISTING))
        network.execute {
            val result = runCatching { work(store.s3() ?: throw IOException()) }
            main.post {
                syncing = false
                result.onSuccess {
                    store.synced = System.currentTimeMillis()
                    tell(Status(Step.OK))
                }.onFailure { e ->
                    Log.w("fgallery", "sync failed", e)
                    tell(Status(Step.FAILED, problem = explain(e)))
                }
            }
        }
    }

    fun explain(e: Throwable) = when {
        e is S3.Failed && e.status == 403 -> app.getString(R.string.denied)
        e is S3.Failed && e.status == 404 -> app.getString(R.string.no_bucket)
        e is java.net.SocketTimeoutException -> app.getString(R.string.no_answer)
        e is java.net.UnknownHostException || e is java.net.ConnectException -> app.getString(R.string.offline)
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun tell(s: Status) {
        if (Looper.myLooper() != Looper.getMainLooper()) return main.post { tell(s) }.let {}
        status = s
        onStatus?.invoke()
    }

    private fun work(s3: S3) {
        val listed = s3.listAll().filter { isShown(it.key) && it.size > 0 }
        tell(Status(Step.INDEX))
        readIndex(s3)
        val before = disk.submit(Callable { remotes ?: store.loadBucket() }).get()
        val old = Library.Index.of(before)
        val new = if (store.index.exists()) {
            GZIPInputStream(store.index.inputStream()).bufferedReader().useLines { Library.Index.read(it) }
        } else null
        var joined = listed.map { f ->
            Remote(f.key, f.size, f.etag, wall(f.modified), new?.find(f.key, f.size, f.etag) ?: old.find(f.key, f.size, f.etag))
        }
        publish(joined)
        syncFavourites(s3)
        fetchPacks(s3, joined)
        joined = makeMissing(s3, joined)
        publish(joined)
    }

    private fun publish(list: List<Remote>) {
        disk.execute {
            remotes = list
            store.saveBucket(list)
        }
        refresh()
    }

    private fun readIndex(s3: S3) {
        val entry = s3.find("$HOME/", "index.json.gz") ?: return
        if (entry.etag == store.indexTag && store.index.exists()) return
        s3.download(entry.key, entry.size, store.index)
        store.indexTag = entry.etag
    }

    private fun fetchPacks(s3: S3, list: List<Remote>) {
        val wanted = list.mapNotNull { it.about?.thumb?.file }.filter { it.startsWith("packs/") }.toSet()
        val missing = wanted.filterNot { File(store.files, it).exists() }
        if (missing.isEmpty()) return
        val sizes = s3.list("$HOME/packs/").associate { it.key to it.size }
        val pool = Executors.newFixedThreadPool(3)
        try {
            tell(Status(Step.PACKS, 0, missing.size))
            val jobs = missing.map { name ->
                pool.submit(Callable {
                    val target = File(store.files, name)
                    val size = sizes["$HOME/$name"] ?: throw IOException("A pack of thumbnails is missing")
                    val fresh = File(store.files, "$name.new")
                    s3.download("$HOME/$name", size, fresh)
                    // A pack is named after its content.
                    val sum = fresh.inputStream().use { i -> MessageDigest.getInstance("SHA-1").also { d -> i.copyTo(java.security.DigestOutputStream(java.io.OutputStream.nullOutputStream(), d)) }.digest() }
                    if (!target.name.startsWith(S3.hex(sum).take(16))) throw IOException("A pack of thumbnails is damaged").also { fresh.delete() }
                    fresh.renameTo(target)
                })
            }
            jobs.forEachIndexed { i, job ->
                try { job.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
                tell(Status(Step.PACKS, i + 1, missing.size))
                main.post { thumbs.retry(); onChange?.invoke() }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    /** Files that were added since tools/index.py ran last, and that are not on the phone. */
    private fun makeMissing(s3: S3, list: List<Remote>): List<Remote> {
        val here = disk.submit(Callable { if (mayRead()) readPhone().map { it.path to it.size }.toSet() else emptySet() }).get()
        val todo = list.filter { it.about == null && (it.path to it.size) !in here }
        if (todo.isEmpty()) return list
        val made = HashMap<String, About>()
        todo.forEachIndexed { i, r ->
            tell(Status(Step.MAKING, i + 1, todo.size))
            try {
                made[r.path] = make(s3, r)
            } catch (e: S3.Failed) {
                Log.w("fgallery", "no thumbnail", e)
            } catch (e: IOException) {
                if (e is ImageDecoder.DecodeException) made[r.path] = About(r.modified, true, 0, 0, 0f, 0x808080, null, true) else throw e
            } catch (e: RuntimeException) {     // MediaMetadataRetriever's way of saying that it cannot read a video
                Log.w("fgallery", "no thumbnail", e)
            }
        }
        return list.map { r -> made[r.path]?.let { Remote(r.path, r.size, r.etag, r.modified, it) } ?: r }
    }

    private fun make(s3: S3, r: Remote): About {
        var seconds = 0f
        var taken: Long? = null
        val w: Int
        val h: Int
        val picture: Bitmap
        if (isVideo(r.path)) {
            MediaMetadataRetriever().use { m ->
                m.setDataSource(s3.link(r.path), emptyMap())
                fun number(key: Int) = m.extractMetadata(key)?.toIntOrNull() ?: 0
                val turned = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0
                val a = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                val b = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                w = if (turned) b else a
                h = if (turned) a else b
                seconds = number(MediaMetadataRetriever.METADATA_KEY_DURATION) / 1000f
                picture = m.getFrameAtTime(1_000_000) ?: throw RuntimeException("no frame")
            }
        } else {
            val file = File.createTempFile("make", null, app.cacheDir)
            try {
                s3.download(r.path, r.size, file)
                taken = runCatching { ExifInterface(file).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)?.let {
                    LocalDateTime.parse(it.replaceFirst(":", "-").replaceFirst(":", "-").replace(' ', 'T')).toEpochSecond(ZoneOffset.UTC)
                } }.getOrNull()
                var size = 0 to 0
                picture = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, info, _ ->
                    size = info.size.width to info.size.height
                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val scale = minOf(1f, 360f / minOf(size.first, size.second), 720f / maxOf(size.first, size.second))
                    d.setTargetSize(maxOf(1, (size.first * scale).toInt()), maxOf(1, (size.second * scale).toInt()))
                }
                w = size.first
                h = size.second
            } finally {
                file.delete()
            }
        }
        val scale = minOf(1f, 360f / minOf(picture.width, picture.height), 720f / maxOf(picture.width, picture.height))
        val small = Bitmap.createScaledBitmap(picture, maxOf(1, (picture.width * scale).toInt()), maxOf(1, (picture.height * scale).toInt()), true)
        val name = "own/" + S3.hex(MessageDigest.getInstance("SHA-1").digest("${r.etag}-${r.size}".toByteArray())) + ".webp"
        val file = File(store.files, name)
        file.outputStream().use { small.compress(Bitmap.CompressFormat.WEBP_LOSSY, 72, it) }
        val color = Bitmap.createScaledBitmap(small, 1, 1, true).getPixel(0, 0) and 0xFFFFFF
        val named = Dates.fromName(r.path.substringAfterLast('/'))
        return About(taken ?: named ?: r.modified, taken == null && named == null, w, h, seconds, color, Thumb(name, 0, file.length().toInt()), false)
    }

    // ------------------------------------------------------------ favourites

    fun setFavourite(some: List<Photo>, on: Boolean) {
        some.forEach { store.favourites.set(it, on) }
        store.saveFavourites()
        onChange?.invoke()
        if (!syncing && (onWifi() || mobileAllowed)) network.execute {
            runCatching { store.s3()?.let(::syncFavourites) }.onFailure { Log.w("fgallery", "favourites are sent later", it) }
        }
    }

    private fun <T> onMain(block: () -> T): T = java.util.concurrent.FutureTask(Callable { block() }).also { main.post(it) }.get()

    private fun syncFavourites(s3: S3) {
        if (!store.favouritesPulled) {
            val there = s3.read(FAVOURITES)?.decodeToString()?.let(Favourites::fromJson)
            onMain {
                if (there != null) {
                    val mine = store.favourites.size > 0
                    store.favourites.addAll(there)
                    store.saveFavourites()
                    if (!mine) store.favouritesChanged = 0
                    onChange?.invoke()
                }
                store.favouritesPulled = true
            }
        }
        val (count, text) = onMain { store.favouritesChanged to store.favourites.toJson() }
        if (count == 0) return
        s3.write(FAVOURITES, text.toByteArray(), "application/json")
        onMain { if (store.favouritesChanged == count) store.favouritesChanged = 0 }
    }

    companion object {
        private const val HOME = ".fgallery"
        private const val FAVOURITES = "$HOME/favourites.json"
        @Volatile private var only: Gallery? = null
        fun get(context: Context) = only ?: synchronized(this) { only ?: Gallery(context.applicationContext).also { only = it } }
    }
}
