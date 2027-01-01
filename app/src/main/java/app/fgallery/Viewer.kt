package app.fgallery

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.OverScroller
import app.fgallery.core.Photo
import app.fgallery.core.trashedFrom
import app.fgallery.core.wallDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** One photo or video over the whole screen. Grows out of its tile, and goes back into it. */
@SuppressLint("ViewConstructor")
class Viewer(private val activity: Activity, private val ui: Ui, private val gallery: Gallery, private val originals: Originals) : FrameLayout(activity) {
    /** Where a photo's tile is, and which tile to leave empty. */
    var tileOf: (Photo) -> RectF? = { null }
    var onHole: (Photo?) -> Unit = {}
    var onClosed: () -> Unit = {}
    var onShare: (Photo) -> Unit = {}
    var onDelete: (Photo) -> Unit = {}
    var onEdit: (Photo, Bitmap) -> Unit = { _, _ -> }
    /** A new file that is shown as soon as the library knows it. */
    var awaited: String? = null
    var onRestore: (Photo) -> Unit = {}
    private var deleted = false     // shows the trash

    private class Page(val photo: Photo) {
        @Volatile var gone = false
        var sharp: Bitmap? = null
        var full: Bitmap? = null
        var fullAsked = false
        var problem: String? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val loader = Executors.newFixedThreadPool(3)
    private val pages = HashMap<Int, Page>()
    private var photos: List<Photo> = emptyList()
    private var index = 0
    val open get() = visibility == VISIBLE
    private var closing = false
    val current get() = photos.getOrNull(index)

    private var slide = 0f          // how far the pages are dragged sideways
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var pullX = 0f          // dragging down to close
    private var pullY = 0f
    private var dark = 0f           // the black behind the photo, 0 to 1
    private var flight: RectF? = null   // the place of the photo while it opens or closes
    private var mover: ValueAnimator? = null
    private val scroller = OverScroller(activity)

    private val stage = Stage()
    private val player = Player(activity, ui)
    private val title = ui.text("", 16f, Color.WHITE, bold = true)
    private val detail = ui.text("", 13f, Color.argb(200, 255, 255, 255))
    private val heart = ui.iconButton(R.drawable.heart, R.string.favourite, Color.WHITE) { toggleHeart() }
    private val share = ui.iconButton(R.drawable.share, R.string.share, Color.WHITE) { current?.let(onShare) }
    private val edit = ui.iconButton(R.drawable.crop, R.string.edit, Color.WHITE) {
        // Only what can be seen can be edited. One that is still loading gets a moment.
        current?.let { p -> pages[index]?.sharp?.let { onEdit(p, it) } ?: ui.toast(activity.getString(R.string.still_loading)) }
    }
    private val restore = ui.iconButton(R.drawable.restore, R.string.restore, Color.WHITE) { current?.let(onRestore) }
    private val top = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.argb(150, 0, 0, 0), 0))
        addView(title)
        addView(detail)
    }
    private val bottom = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(Color.argb(150, 0, 0, 0), 0))
        addView(player.controls, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        addView(ui.row().apply {
            gravity = Gravity.CENTER
            listOf(heart, restore, share, edit, ui.iconButton(R.drawable.delete, R.string.delete, Color.WHITE) { current?.let(onDelete) })
                .forEach { addView(it, LinearLayout.LayoutParams(ui.dp(72), ui.dp(56))) }
        })
    }
    private var chrome = true

    init {
        visibility = GONE
        addView(stage, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(player, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(top, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
        addView(bottom, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            top.setPadding(ui.dp(18) + bars.left, bars.top + ui.dp(10), ui.dp(18) + bars.right, ui.dp(28))
            bottom.setPadding(bars.left, ui.dp(24), bars.right, bars.bottom + ui.dp(4))
            insets
        }
        player.onStarted = { stage.invalidate() }
    }

    // ------------------------------------------------------------ opening and closing

    fun show(list: List<Photo>, at: Int, from: RectF?, trash: Boolean = false) {
        photos = list
        deleted = trash
        heart.visibility = if (trash) GONE else VISIBLE
        share.visibility = heart.visibility
        restore.visibility = if (trash) VISIBLE else GONE
        index = at
        closing = false
        reset()
        visibility = VISIBLE
        setChrome(true, now = true)
        top.alpha = 0f
        bottom.alpha = 0f
        load()
        describe()
        onHole(current)
        post {
            val goal = fit(list[at])
            fly(from ?: RectF(goal).apply { inset(width() * .1f, height() * .1f) }, goal, 1f) {
                flight = null
                arrived()
            }
            listOf(top, bottom).forEach { it.animate().alpha(1f).setStartDelay(120).setDuration(150).start() }
        }
    }

    fun close() {
        if (!open || closing) return
        closing = true
        player.stop()
        scroller.forceFinished(true)
        val from = flight ?: rect(photos[index])
        setChrome(false, bars = true)
        val tile = tileOf(photos[index])
        fly(from, tile ?: RectF(from).apply { inset(width() * .2f, height() * .2f) }, 0f) { finish() }
    }

    private fun finish() {
        visibility = GONE
        flight = null
        closing = false
        pages.values.forEach { it.gone = true }
        pages.clear()
        photos = emptyList()
        awaited = null
        onHole(null)
        onClosed()
    }

    private fun fly(a: RectF, b: RectF, black: Float, end: () -> Unit) {
        val before = dark
        animate(260, end) { t ->
            flight = RectF(a.left + (b.left - a.left) * t, a.top + (b.top - a.top) * t, a.right + (b.right - a.right) * t, a.bottom + (b.bottom - a.bottom) * t)
            dark = before + (black - before) * t
        }
    }

    private fun animate(ms: Long, end: () -> Unit = {}, step: (Float) -> Unit) {
        mover?.cancel()
        mover = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms
            interpolator = DecelerateInterpolator(1.8f)
            addUpdateListener {
                step(it.animatedValue as Float)
                stage.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(a: Animator) { cancelled = true }
                override fun onAnimationEnd(a: Animator) { if (!cancelled) end() }
            })
            start()
        }
    }

    private fun reset() {
        mover?.cancel()
        scroller.forceFinished(true)
        slide = 0f; zoom = 1f; panX = 0f; panY = 0f; pullX = 0f; pullY = 0f
    }

    /** The library changed while this is open. */
    fun update(list: List<Photo>) {
        if (!open || closing) return
        val key = current?.key ?: return
        val new = awaited?.let { path -> list.indexOfFirst { p -> p.copies.any { it.path == path } } } ?: -1
        if (new >= 0) {
            awaited = null
            return jump(list, new)
        }
        val i = list.indexOfFirst { it.key == key }
        if (i < 0) {
            // It was deleted or moved: the next one takes its place.
            if (list.isEmpty()) return close()
            return jump(list, min(index, list.size - 1))
        }
        photos = list
        if (i != index) {
            // The neighbours may be others now; the open one keeps its picture.
            val held = pages.remove(index)
            pages.values.forEach { it.gone = true }
            pages.clear()
            index = i
            if (held != null) pages[i] = held
        }
        load()
        describe()
    }

    private fun jump(list: List<Photo>, to: Int) {
        player.stop()
        reset()
        pages.values.forEach { it.gone = true }
        pages.clear()
        photos = list
        index = to
        onHole(current)
        load()
        describe()
        arrived()
        stage.invalidate()
    }

    // ------------------------------------------------------------ pictures

    private fun load() {
        pages.keys.filter { abs(it - index) > 1 }.forEach { pages.remove(it)!!.gone = true }
        for (i in listOf(index, index + 1, index - 1)) {
            val photo = photos.getOrNull(i) ?: continue
            if (pages[i]?.let { it.problem == null } == true) continue   // one that failed gets another try
            // On mobile data only the photo that is looked at is fetched.
            if (i != index && photo.local == null && !gallery.onWifi() && originals.cached(photo) == null) continue
            val page = Page(photo)
            pages[i] = page
            if (!photo.video) read(page, full = false)
        }
    }

    private fun read(page: Page, full: Boolean) {
        loader.execute {
            if (page.gone) return@execute
            val result = runCatching { decode(page.photo, full) }
            main.post {
                if (page.gone) return@post
                result.onSuccess { if (full) page.full = it else page.sharp = it }
                    .onFailure { if (!full) { page.problem = gallery.explain(it); if (pages[index] === page) describe() } }
                stage.invalidate()
            }
        }
    }

    private fun decode(photo: Photo, full: Boolean): Bitmap {
        val uri = originals.uri(photo)
        val source = if (uri != null) ImageDecoder.createSource(activity.contentResolver, uri) else ImageDecoder.createSource(originals.file(photo))
        return ImageDecoder.decodeBitmap(source) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_HARDWARE
            val w = info.size.width.toFloat()
            val h = info.size.height.toFloat()
            // Larger pictures than this cannot be drawn.
            val most = min(sqrt(24_000_000 / (w * h)), 8000 / max(w, h))
            // The viewer itself has no size yet when it opens for the first time.
            val around = parent as View
            val screen = min(around.width / w, around.height / h)
            val scale = min(1f, if (full) most else min(screen, most))
            if (scale < 1) d.setTargetSize(max(1, (w * scale).toInt()), max(1, (h * scale).toInt()))
        }
    }

    private fun sharpen() {
        val page = pages[index] ?: return
        val sharp = page.sharp ?: return
        if (zoom < 1.2f || page.fullAsked || page.photo.w <= sharp.width * 1.1f) return
        page.fullAsked = true
        read(page, full = true)
    }

    private fun describe() {
        val p = current ?: return
        title.text = DATE.format(wallDate(p.taken))
        val place = when {
            p.remote == null -> R.string.not_backed_up
            p.local == null -> R.string.in_bucket
            else -> null
        }
        detail.text = pages[index]?.problem?.let { activity.getString(R.string.open_failed, it) } ?: listOfNotNull(
            p.copies.map { c -> (if (deleted) trashedFrom(c.path).substringBeforeLast('/', "") else c.album).substringAfterLast('/') }.distinct().joinToString(", "), ui.size(p.first.size),
            place?.let(activity::getString), if (p.guessed) activity.getString(R.string.guessed_date) else null,
        ).filter { it != "" }.joinToString(" · ")
        val on = p in gallery.store.favourites
        heart.setImageDrawable(ui.icon(if (on) R.drawable.heart_full else R.drawable.heart, if (on) Color.rgb(0xFF, 0x5A, 0x6E) else Color.WHITE))
        heart.isSelected = on
        player.controls.visibility = if (p.video) VISIBLE else GONE
        // An edited GIF would be a single frame.
        edit.visibility = if (p.video || deleted || p.first.name.endsWith(".gif", ignoreCase = true)) GONE else VISIBLE
    }

    private fun toggleHeart() {
        val p = current ?: return
        gallery.setFavourite(listOf(p), p !in gallery.store.favourites)
        describe()
        heart.scaleX = .7f
        heart.scaleY = .7f
        heart.animate().scaleX(1f).scaleY(1f).setDuration(180).start()
    }

    /** The movement has ended and this photo stays. */
    private fun arrived() {
        val p = current ?: return
        if (!p.video) return
        val uri = originals.uri(p)
        val free = uri != null || gallery.onWifi()
        player.prepare(uri, p.remote?.path?.takeIf { uri == null }, p.seconds,
            if (free) activity.getString(R.string.play) else activity.getString(R.string.play_size, ui.size(p.first.size)), gallery.store)
        placePlayer()
        if (free) player.play()
    }

    private fun turn(by: Int) {
        val goal = if (index + by in photos.indices) by else 0
        if (goal != 0) player.stop()
        val from = slide
        val to = -goal * pageWidth()
        animate(240, {
            if (goal != 0) {
                index += goal
                reset()
                onHole(current)
                load()
                describe()
                arrived()
            }
        }) { slide = from + (to - from) * it; placePlayer() }
    }

    private fun setChrome(on: Boolean, now: Boolean = false, bars: Boolean = on) {
        chrome = on
        for (v in listOf(top, bottom)) {
            v.animate().cancel()
            if (on) v.visibility = VISIBLE
            if (now) v.alpha = if (on) 1f else 0f
            else v.animate().alpha(if (on) 1f else 0f).setStartDelay(0).setDuration(150).withEndAction { if (!on) v.visibility = INVISIBLE }.start()
        }
        activity.window.insetsController?.run { if (bars) show(WindowInsets.Type.systemBars()) else hide(WindowInsets.Type.systemBars()) }
    }

    fun pause() = player.pause()

    fun destroy() {
        player.stop()
        loader.shutdownNow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        if (open && oldw > 0) {
            slide = 0f; zoom = 1f; panX = 0f; panY = 0f
            post { placePlayer() }
        }
    }

    // ------------------------------------------------------------ geometry

    private fun pageWidth() = (width + ui.dp(20)).toFloat()

    private fun fit(p: Photo): RectF {
        val picture = pages.values.find { it.photo === p }?.sharp ?: gallery.thumbs.get(p)?.bitmap
        val w = (if (p.w > 0) p.w else picture?.width ?: 1).toFloat()
        val h = (if (p.h > 0) p.h else picture?.height ?: 1).toFloat()
        val scale = min(width / w, height / h)
        return RectF(0f, 0f, w * scale, h * scale).apply { offset((width - width()) / 2, (height - height()) / 2) }
    }

    private fun RectF.scale(s: Float) = apply {
        val x = centerX()
        val y = centerY()
        set(x - width() / 2 * s, y - height() / 2 * s, x + width() / 2 * s, y + height() / 2 * s)
    }

    /** Where the current photo is now. */
    private fun rect(p: Photo) = fit(p).scale(zoom * (1 - min(.45f, max(0f, pullY) / max(1, height) * .7f))).apply { offset(panX + pullX + slide, panY + pullY) }

    private fun holdPan() {
        val f = fit(photos[index])
        val x = max(0f, (f.width() * zoom - width) / 2)
        val y = max(0f, (f.height() * zoom - height) / 2)
        panX = panX.coerceIn(-x, x)
        panY = panY.coerceIn(-y, y)
    }

    private fun zoomTo(value: Float, x: Float, y: Float) {
        val z = value.coerceIn(1f, 12f)
        val dx = x - width / 2 - panX
        val dy = y - height / 2 - panY
        panX += dx - dx * z / zoom
        panY += dy - dy * z / zoom
        zoom = z
        holdPan()
        stage.invalidate()
    }

    private fun placePlayer() {
        val p = current ?: return
        if (!p.video || width == 0) return
        player.place(fit(p), rect(p))
    }

    private inner class Stage : View(activity) {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val plain = Paint()
        private val source = Rect()

        override fun onDraw(canvas: Canvas) {
            canvas.drawColor(Color.argb((dark * 255).toInt(), 0, 0, 0))
            if (photos.isEmpty()) return
            val f = flight
            if (f != null) return draw(canvas, index, f)
            draw(canvas, index, rect(photos[index]))
            if (slide < 0) side(canvas, 1)
            if (slide > 0) side(canvas, -1)
        }

        private fun side(canvas: Canvas, by: Int) {
            val p = photos.getOrNull(index + by) ?: return
            draw(canvas, index + by, fit(p).apply { offset(slide + by * pageWidth(), 0f) })
        }

        private fun draw(canvas: Canvas, i: Int, to: RectF) {
            val photo = photos.getOrNull(i) ?: return
            val page = pages[i]
            val bitmap = page?.full ?: page?.sharp ?: gallery.thumbs.get(photo)?.bitmap
            if (bitmap == null) {
                plain.color = photo.color or (0xFF shl 24)
                plain.alpha = 120
                canvas.drawRect(to, plain)
                return
            }
            PhotoGrid.crop(bitmap, to, source)
            canvas.drawBitmap(bitmap, source, to, paint)
        }

        override fun computeScroll() {
            if (!scroller.computeScrollOffset()) return
            panX = scroller.currX.toFloat()
            panY = scroller.currY.toFloat()
            holdPan()
            postInvalidateOnAnimation()
        }
    }

    // ------------------------------------------------------------ touch

    private enum class Drag { NONE, PAGE, PAN, CLOSE }
    private var drag = Drag.NONE
    private var pinched = false

    private val scales = ScaleGestureDetector(activity, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector) = drag == Drag.NONE || drag == Drag.PAN
        override fun onScale(d: ScaleGestureDetector): Boolean {
            if (photos[index].video) return true
            pinched = true
            zoomTo(zoom * d.scaleFactor, d.focusX, d.focusY)
            return true
        }
        override fun onScaleEnd(d: ScaleGestureDetector) = sharpen()
    })

    private val gestures = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            scroller.forceFinished(true)
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            setChrome(!chrome)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (photos[index].video) return true
            val f = fit(photos[index])
            val goal = if (zoom > 1.05f) 1f else max(2.5f, max(width / f.width(), height / f.height()))
            val from = zoom
            animate(240, ::sharpen) { zoomTo(from + (goal - from) * it, e.x, e.y) }
            return true
        }

        override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
            if (drag == Drag.NONE) {
                val sideways = abs(dx) > abs(dy)
                val edge = abs(panX + (if (dx > 0) -1 else 1)) > max(0f, (fit(photos[index]).width() * zoom - width) / 2)
                drag = when {
                    zoom > 1.02f && !(sideways && edge) -> Drag.PAN
                    sideways -> Drag.PAGE
                    else -> Drag.CLOSE
                }
            }
            when (drag) {
                Drag.PAN -> { panX -= dx; panY -= dy; holdPan() }
                Drag.PAGE -> slide -= if (slide > 0 && index == 0 || slide < 0 && index == photos.size - 1) dx / 3 else dx
                Drag.CLOSE -> {
                    pullX -= dx
                    pullY -= dy
                    dark = 1 - min(.8f, max(0f, pullY) / height * 1.6f)
                    if (chrome) { top.alpha = max(0f, dark * 5 - 4); bottom.alpha = top.alpha }
                }
                Drag.NONE -> Unit
            }
            placePlayer()
            stage.invalidate()
            return true
        }

        override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
            when (drag) {
                Drag.PAN -> {
                    scroller.fling(panX.toInt(), panY.toInt(), vx.toInt(), vy.toInt(), -50_000, 50_000, -50_000, 50_000)
                    stage.invalidate()
                }
                Drag.PAGE -> if (abs(vx) > ui.dp(300)) {
                    drag = Drag.NONE
                    turn(if (vx < 0 && slide < 0) 1 else if (vx > 0 && slide > 0) -1 else 0)
                }
                Drag.CLOSE -> if (vy > ui.dp(700)) { drag = Drag.NONE; close() }
                Drag.NONE -> Unit
            }
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (closing || flight != null || photos.isEmpty()) return true
        // A page that is still moving arrives first.
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            if (mover?.isRunning == true) mover?.end()
            drag = Drag.NONE
            pinched = false
        }
        scales.onTouchEvent(e)
        if (!scales.isInProgress && !pinched) gestures.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            when (drag) {
                Drag.PAGE -> turn(if (slide < -width * .4f) 1 else if (slide > width * .4f) -1 else 0)
                Drag.CLOSE -> if (pullY > height * .16f) close() else {
                    val x = pullX
                    val y = pullY
                    val d = dark
                    animate(200) { t ->
                        pullX = x * (1 - t); pullY = y * (1 - t); dark = d + (1 - d) * t
                        if (chrome) { top.alpha = dark; bottom.alpha = dark }
                        placePlayer()
                    }
                }
                else -> Unit
            }
            drag = Drag.NONE
        }
        return true
    }

    private companion object {
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM yyyy, HH:mm", Locale.ENGLISH)
    }
}
