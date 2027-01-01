package app.fgallery

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import app.fgallery.core.Local
import app.fgallery.core.Remote
import app.fgallery.core.S3
import app.fgallery.core.Sums
import app.fgallery.core.Uploader
import app.fgallery.core.wall
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Uploads what is only on the phone. Runs as a job of Android's, so it goes on when the app is closed. */
class Backup(private val app: Context, private val store: Store, private val files: PhoneFiles, private val gallery: Gallery) {
    /** [left] is in bytes. [skipped] files could not be read or changed while they were uploaded. */
    class State(val running: Boolean, val done: Int = 0, val total: Int = 0, val left: Long = 0, val skipped: Int = 0, val problem: String = "")

    private val main = Handler(Looper.getMainLooper())
    private val jobs = app.getSystemService(JobScheduler::class.java)
    private val uploader get() = store.s3()?.let { Uploader(it, File(store.files, "upload.json")) }
    private val running = AtomicBoolean()
    @Volatile private var again = false
    @Volatile private var resting = false
    /** Read on the main thread. */
    var state = State(false)
        private set

    /** Files that are being uploaded. Moving or deleting them in the bucket waits until they are there. */
    val busy: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // ------------------------------------------------------------ when

    fun turn(on: Boolean) {
        store.backup = on
        if (on) {
            watch()
            jobs.schedule(job(DAILY).setPeriodic(6 * 3600_000L).setPersisted(true).setRequiredNetwork(WIFI).build())
            wake()
        } else {
            listOf(NOW, WATCH, DAILY).forEach(jobs::cancel)
            tell(State(false))
        }
    }

    private fun job(id: Int) = JobInfo.Builder(id, ComponentName(app, BackupJob::class.java))

    /** Starts as soon as there is Wi-Fi. */
    fun wake() {
        if (!store.backup) return
        // Scheduling a job again stops it if it runs, or is about to. Only one that rests after a failure is called back.
        if (running.get()) again = true
        else if (resting || jobs.getPendingJob(NOW) == null) schedule()
    }

    private fun schedule() {
        jobs.schedule(job(NOW).setRequiredNetwork(WIFI).setPersisted(true).setBackoffCriteria(60_000, JobInfo.BACKOFF_POLICY_LINEAR).build())
    }

    /** After Android took the time or the Wi-Fi away: a new job has not failed yet, so it need not wait longer each time. */
    fun afterStop() { if (store.backup) schedule() }

    /** There is Wi-Fi again. */
    fun onWifi() { if (resting) wake() }

    /** Lets Android wake the app when a photo is added. This holds for one time only. */
    fun watch(renew: Boolean = false) {
        if (!store.backup || !renew && jobs.getPendingJob(WATCH) != null) return
        jobs.schedule(job(WATCH).setTriggerContentUpdateDelay(10_000).setTriggerContentMaxDelay(120_000).apply {
            for (uri in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI))
                addTriggerContentUri(JobInfo.TriggerContentUri(uri, JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS))
        }.build())
    }

    // ------------------------------------------------------------ what

    private fun tell(s: State) = main.post { state = s; gallery.onStatus?.invoke() }

    /** False if there is more to do later. Not on the main thread. One at a time: a second one waits. */
    @Synchronized fun run(stop: () -> Boolean): Boolean {
        running.set(true)
        resting = false
        try {
            do {
                again = false
                if (!once(stop)) { resting = true; return false }
            } while (again)
            return true
        } finally {
            running.set(false)
        }
    }

    private fun once(stop: () -> Boolean): Boolean {
        val s3 = store.s3()
        val uploader = uploader
        if (!store.backup || s3 == null || uploader == null || !files.allowed()) return true
        fun over() = stop() || !store.backup || !gallery.onWifi()
        if (over()) return false
        // A list of the bucket that is too old would mean many needless questions.
        val listed = CountDownLatch(1)
        gallery.whenSynced(12 * 3600_000L) { listed.countDown() }
        while (!listed.await(1, TimeUnit.SECONDS)) if (over()) return false
        if (store.synced == 0L) return false

        gallery.pushAndWait()
        val (large, small) = gallery.unsaved().sortedByDescending { it.modified }.partition { uploader.isLarge(it.size) }
        val begun = uploader.begun()
        val order = large.sortedByDescending { it.path == begun }
        val total = small.size + large.size
        var left = (small + large).sumOf { it.size }
        var done = 0
        var skipped = 0
        var told = 0L
        val counting = Any()    // not this object, which is locked for the whole run
        fun show(now: Boolean = false) {
            val t = System.currentTimeMillis()
            if (now || t - told > 500) { told = t; tell(State(true, done, total, left, skipped)) }
        }
        fun count(ok: Boolean) { synchronized(counting) { done++; if (!ok) skipped++; Log.i("fgallery", "backup $done of $total"); show() } }
        if (total > 0) show(true)
        val pool = Executors.newFixedThreadPool(3)
        try {
            if (begun != null && large.none { it.path == begun }) uploader.abandon()
            // Photos first: many of them are safe before a long video is.
            val tasks = small.map { l -> pool.submit { count(one(s3, uploader, l, ::over) { n -> synchronized(counting) { left -= n } }) } }
            for (t in tasks) try { t.get() } catch (e: ExecutionException) { throw e.cause ?: e }
            for (l in order) count(one(s3, uploader, l, ::over) { n -> synchronized(counting) { left -= n; show() } })
            store.backedUp = System.currentTimeMillis()
            tell(State(false, skipped = skipped))
            return true
        } catch (e: Uploader.Stopped) {
            tell(State(false))
            return false
        } catch (e: IOException) {
            Log.w("fgallery", "backup stopped", e)
            tell(State(false, problem = gallery.explain(e)))
            return false
        } finally {
            pool.shutdownNow()
            gallery.saveNow()
        }
    }

    /** False if this file was left out. Another error ends the run, because it would meet the next file too. */
    private fun one(s3: S3, uploader: Uploader, l: Local, over: () -> Boolean, sent: (Long) -> Unit): Boolean {
        if (over()) throw Uploader.Stopped()
        busy += l.path
        try {
            val file = files.file(l.path)
            if (files.size(l.path) != l.size || gallery.isChanging(l.path)) return false
            val there = s3.head(l.path)
            val etag = if (there != null && there.size == l.size && Sums.matches(file, there.etag) != false) there.etag.also { sent(l.size) }     // Zimly was faster
            else {
                // Another version: it goes to the trash, nothing is overwritten.
                if (there != null && !gallery.replaceInBucket(l.path, there)) return false
                uploader.send(l.path, file, Uploader.type(l.path), over, sent) ?: return false
            }
            gallery.uploaded(Remote(l.path, l.size, etag, wall(Instant.now()), null))
            return true
        } catch (e: FileNotFoundException) {
            Log.w("fgallery", "not readable", e)
            return false
        } catch (e: S3.Failed) {
            if (e.status != 400) throw e
            Log.w("fgallery", "refused", e)
            return false
        } finally {
            busy -= l.path
            gallery.resume()
        }
    }

    companion object {
        const val NOW = 1
        const val WATCH = 2
        const val DAILY = 3
        /** Wi-Fi, also through a VPN and also when Android calls it metered. */
        private val WIFI: NetworkRequest = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build()
    }
}

class BackupJob : JobService() {
    private var stop = AtomicBoolean()      // of the latest start

    override fun onStartJob(params: JobParameters): Boolean {
        val backup = Gallery.get(this).backup
        if (params.jobId != Backup.NOW) {
            backup.wake()
            // Before this one ends, so that no photo falls in between.
            backup.watch(renew = params.jobId == Backup.WATCH)
            return false
        }
        val mine = AtomicBoolean()
        stop = mine
        kotlin.concurrent.thread(name = "backup") {
            val finished = try {
                backup.run { mine.get() }
            } catch (e: Exception) {
                Log.e("fgallery", "backup failed", e)
                false
            }
            Log.i("fgallery", "backup ${if (finished) "finished" else "goes on later"}")
            if (!mine.get()) jobFinished(params, !finished)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stop.set(true)
        if (params.jobId == Backup.NOW) Gallery.get(this).backup.afterStop()
        return false
    }
}
