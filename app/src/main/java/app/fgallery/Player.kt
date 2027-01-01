package app.fgallery

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar

/** Plays one video with Android's own player. Videos in the bucket are streamed, never downloaded first. */
@SuppressLint("ViewConstructor")
class Player(private val activity: Activity, private val ui: Ui) : FrameLayout(activity), TextureView.SurfaceTextureListener {
    var onStarted: () -> Unit = {}

    private val main = Handler(Looper.getMainLooper())
    private val screen = TextureView(activity).apply { surfaceTextureListener = this@Player; isOpaque = false; alpha = 0f }
    private val start = ui.text("", 15f, Color.WHITE, bold = true).apply {
        gravity = Gravity.CENTER
        setPadding(ui.dp(14), 0, ui.dp(22), 0)
        setCompoundDrawablesRelativeWithIntrinsicBounds(ui.icon(R.drawable.play, Color.WHITE), null, null, null)
        compoundDrawablePadding = ui.dp(6)
        background = ui.box(Color.argb(150, 0, 0, 0), 28)
        setOnClickListener { play() }
    }
    private val waiting = ProgressBar(activity).apply { indeterminateTintList = ColorStateList.valueOf(Color.WHITE) }
    private val toggle = ui.iconButton(R.drawable.play, R.string.play, Color.WHITE) { if (media?.let { ready && it.isPlaying } == true) pause() else play() }
    private val now = ui.text("0:00", 13f, Color.WHITE)
    private val whole = ui.text("0:00", 13f, Color.WHITE)
    private val bar = SeekBar(activity).apply {
        progressTintList = ColorStateList.valueOf(Color.WHITE)
        thumbTintList = progressTintList
        progressBackgroundTintList = ColorStateList.valueOf(Color.argb(160, 255, 255, 255))
    }
    val controls = ui.row().apply {
        setPadding(ui.dp(8), 0, ui.dp(18), 0)
        addView(toggle)
        addView(now)
        addView(bar, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(whole)
    }

    private var media: MediaPlayer? = null
    private var source: (MediaPlayer) -> Unit = {}
    private var surface: Surface? = null
    private var ready = false
    private var wanted = false
    private var dragging = false

    init {
        addView(screen)
        addView(start, LayoutParams(WRAP_CONTENT, ui.dp(56), Gravity.CENTER))
        addView(waiting, LayoutParams(ui.dp(44), ui.dp(44), Gravity.CENTER))
        visibility = GONE
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(b: SeekBar, value: Int, user: Boolean) {
                if (user) now.text = PhotoGrid.time(value / 1000f)
            }
            override fun onStartTrackingTouch(b: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(b: SeekBar) {
                dragging = false
                if (ready) media?.seekTo(b.progress.toLong(), MediaPlayer.SEEK_CLOSEST) else if (media == null) play()
            }
        })
    }

    fun prepare(uri: Uri?, key: String?, seconds: Float, label: String, store: Store) {
        stop()
        source = { m -> if (uri != null) m.setDataSource(activity, uri) else m.setDataSource(store.s3()!!.link(key!!)) }
        start.text = label
        start.visibility = VISIBLE
        waiting.visibility = GONE
        whole.text = PhotoGrid.time(seconds)
        now.text = PhotoGrid.time(0f)
        bar.max = (seconds * 1000).toInt().coerceAtLeast(1)
        bar.progress = 0
        visibility = VISIBLE
    }

    /** [fit] is the place at rest, [now] where it is during a movement. */
    fun place(fit: RectF, now: RectF) {
        val p = screen.layoutParams as LayoutParams
        if (p.width != fit.width().toInt() || p.height != fit.height().toInt()) {
            p.width = fit.width().toInt()
            p.height = fit.height().toInt()
            p.gravity = Gravity.CENTER
            screen.layoutParams = p
        }
        screen.translationX = now.centerX() - fit.centerX()
        screen.translationY = now.centerY() - fit.centerY()
        screen.scaleX = now.width() / fit.width()
        screen.scaleY = screen.scaleX
        start.translationX = screen.translationX
        start.translationY = screen.translationY
        waiting.translationX = screen.translationX
    }

    fun play() {
        wanted = true
        start.visibility = GONE
        showToggle(true)
        media?.let {
            if (ready) {
                it.start()
                follow()
            }
            return
        }
        waiting.visibility = VISIBLE
        val m = MediaPlayer()
        media = m
        m.setOnPreparedListener {
            ready = true
            bar.max = m.duration.coerceAtLeast(1)
            whole.text = PhotoGrid.time(m.duration / 1000f)
            if (bar.progress > 0) m.seekTo(bar.progress.toLong(), MediaPlayer.SEEK_CLOSEST)
            surface?.let(m::setSurface)
            if (wanted) m.start() else waiting.visibility = GONE
            follow()
        }
        m.setOnInfoListener { _, what, _ ->
            when (what) {
                MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> { screen.alpha = 1f; waiting.visibility = GONE; onStarted() }
                MediaPlayer.MEDIA_INFO_BUFFERING_START -> waiting.visibility = VISIBLE
                MediaPlayer.MEDIA_INFO_BUFFERING_END -> waiting.visibility = GONE
            }
            false
        }
        m.setOnCompletionListener { showToggle(false); wanted = false; bar.progress = bar.max }
        m.setOnErrorListener { _, what, extra ->
            Log.w("fgallery", "player error $what $extra")
            stop(keep = true)
            ui.toast(activity.getString(R.string.video_failed))
            true
        }
        runCatching {
            source(m)
            m.prepareAsync()
        }.onFailure {
            Log.w("fgallery", "player", it)
            stop(keep = true)
            ui.toast(activity.getString(R.string.video_failed))
        }
    }

    fun pause() {
        wanted = false
        if (ready) media?.takeIf { it.isPlaying }?.pause()
        if (media != null) showToggle(false)
    }

    /** [keep] leaves the play button for another try. */
    fun stop(keep: Boolean = false) {
        main.removeCallbacks(tick)
        media?.release()
        media = null
        ready = false
        wanted = false
        screen.alpha = 0f
        waiting.visibility = GONE
        start.visibility = if (keep) VISIBLE else GONE
        showToggle(false)
        if (!keep) visibility = GONE
    }

    private fun showToggle(playing: Boolean) = toggle.setImageDrawable(ui.icon(if (playing) R.drawable.pause else R.drawable.play, Color.WHITE))

    private val tick = Runnable { follow() }
    private fun follow() {
        main.removeCallbacks(tick)
        val m = media ?: return
        if (!ready) return
        if (!dragging && m.isPlaying) {
            bar.progress = m.currentPosition
            now.text = PhotoGrid.time(m.currentPosition / 1000f)
        }
        main.postDelayed(tick, 200)
    }

    override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) {
        surface = Surface(s)
        if (ready) media?.setSurface(surface)
    }
    override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean {
        media?.setSurface(null)
        surface?.release()
        surface = null
        return true
    }
    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) = Unit
    override fun onSurfaceTextureUpdated(s: SurfaceTexture) = Unit
}
