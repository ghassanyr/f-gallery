package app.fgallery

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.EdgeEffect
import android.widget.OverScroller
import app.fgallery.core.Photo
import app.fgallery.core.Plan
import app.fgallery.core.wallDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** All photos in rows by month, drawn in one view so that scrolling stays smooth however many there are. */
@SuppressLint("ViewConstructor")
class PhotoGrid(context: Context, private val ui: Ui, private val thumbs: Thumbs, private val store: Store) : View(context) {
    var onOpen: ((Int) -> Unit)? = null
    var onSelection: (() -> Unit)? = null

    var photos: List<Photo> = emptyList()
        private set
    val selection = LinkedHashMap<String, Photo>()

    /** This one is being shown in full, so its place stays empty. */
    var hole: String? = null
        set(v) { field = v; invalidate() }

    /** Room for the status bar. */
    var above = 0
        set(v) { if (field != v) { field = v; arrange() } }

    /** How much of the top something else hides for now. The photos stay where they are, and the month moves below it. */
    var cover = 0
        set(v) { field = v; invalidate() }
    private val roof get() = above + cover

    /** Room for a title, which scrolls away with the photos. */
    var lead = 0
        set(v) { if (field != v) { field = v; arrange() } }

    /** Told how far down this is, and how visible a title above the photos should be. */
    var onMoved: ((Float, Float) -> Unit)? = null
        set(v) { field = v; tell() }

    private var labels: List<String> = emptyList()
    private var counts = IntArray(0)
    private var plan = Plan(counts, 3, 1, 0, 0, 0)
    private var at = 0f
        set(v) { field = v; tell() }
    private val gap = ui.dp(2)
    private val heading = ui.dp(52)
    private val band = ui.dp(40)        // where the month stays while its photos pass below

    // While pinching, a second plan with other columns is faded in over the first.
    private var other: Plan? = null
        set(v) { field = v; tell() }
    private var otherAt = 0f
    private var mix = 0f
        set(v) { field = v; tell() }
    private var pivotX = 0f
    private var pivotY = 0f
    private var stretch = 1f
    private var settle: ValueAnimator? = null

    private val picture = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 17 * ui.scaled
        color = ui.ink
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11 * ui.scaled
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setShadowLayer(ui.dp(2).toFloat(), 0f, 0f, Color.argb(170, 0, 0, 0))
    }
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 13 * ui.scaled
        color = ui.muted
        textAlign = Paint.Align.RIGHT
    }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val whole = RectF()
    private val phoneOnly = ui.icon(R.drawable.phone_only, Color.WHITE)
    private val tick = ui.icon(R.drawable.check, Color.WHITE)
    private val source = Rect()
    private val target = RectF()
    private val visible = ArrayList<Photo>()
    private var lastWanted: List<Photo> = emptyList()
    private val redraw: () -> Unit = { postInvalidateOnAnimation() }

    private val scroller = OverScroller(context)
    private val topEdge = EdgeEffect(context)
    private val bottomEdge = EdgeEffect(context)
    private var direction = 1

    private fun tell() { onMoved?.invoke(at, if (other == null) 1f else max(0f, 1 - mix * 5)) }

    init { contentDescription = context.getString(R.string.tab_photos) }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        thumbs.listeners += redraw
    }

    override fun onDetachedFromWindow() {
        thumbs.listeners -= redraw
        thumbs.forget(this)
        lastWanted = emptyList()
        super.onDetachedFromWindow()
    }

    // ------------------------------------------------------------ content

    /** Shows these, and stays at the same photo if it is still there. */
    fun show(list: List<Photo>) {
        val held = if (at > 0 && plan.count > 0) photos.getOrNull(plan.firstFrom(at + above + band + plan.tile / 2).coerceAtMost(photos.size - 1)) else null
        val offset = held?.let { plan.top(photos.indexOf(it)) - at } ?: 0f
        photos = list
        group()
        if (selection.isNotEmpty()) {
            val there = list.associateBy { it.key }
            selection.keys.retainAll(there.keys)
            selection.keys.forEach { selection[it] = there[it]!! }
            onSelection?.invoke()
        }
        other = null
        rebuild()
        val i = if (held == null) -1 else list.indexOfFirst { it.key == held.key }
        at = (if (i >= 0) plan.top(i) - offset else at).coerceIn(0f, limit(plan))
        invalidate()
    }

    private fun group() {
        val names = ArrayList<String>()
        val sizes = ArrayList<Int>()
        var from = Long.MAX_VALUE
        for (p in photos) {
            if (p.taken < from || sizes.isEmpty()) {
                val month = wallDate(p.taken).toLocalDate().withDayOfMonth(1)
                from = month.atStartOfDay().toEpochSecond(ZoneOffset.UTC)
                names += MONTH.format(month)
                sizes += 0
            }
            sizes[sizes.size - 1]++
        }
        labels = names
        counts = sizes.toIntArray()
    }

    private fun make(columns: Int) = Plan(counts, columns, max(width, 1), gap, heading, above + lead)
    private fun rebuild() { plan = make(store.columns) }
    private fun limit(p: Plan) = max(0f, p.height + ui.dp(12) - height)

    private fun arrange() {
        val top = if (plan.count > 0 && at > 0) plan.firstFrom(at + above + band).coerceAtMost(plan.count - 1) else 0
        rebuild()
        at = (if (top > 0) plan.top(top) - above - band else at).coerceIn(0f, limit(plan))
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        topEdge.setSize(w, h)
        bottomEdge.setSize(w, h)
        if (w != oldw) return arrange()
        at = at.coerceIn(0f, limit(plan))
        invalidate()
    }

    fun toTop() {
        scroller.forceFinished(true)
        // A long way is cut short, so that it takes no longer than a short one.
        at = min(at, height * 3f)
        scroller.startScroll(0, at.toInt(), 0, -at.toInt(), 350)
        invalidate()
    }

    /** Where a photo is on the screen. Scrolls to it if needed. */
    fun place(key: String): RectF? {
        val i = photos.indexOfFirst { it.key == key }
        if (i < 0 || width == 0) return null
        val top = plan.top(i)
        if (top - at < roof + band) at = top - roof - band
        if (top + plan.tile - at > height) at = top + plan.tile - height
        at = at.coerceIn(0f, limit(plan))
        invalidate()
        val x = plan.left(i)
        return RectF(x, top - at, x + plan.tile, top - at + plan.tile)
    }

    // ------------------------------------------------------------ drawing

    override fun onDraw(canvas: Canvas) {
        visible.clear()
        val o = other
        if (o == null) layer(canvas, plan, at, 1f, 255)
        else {
            val ratio = o.tile / plan.tile
            layer(canvas, plan, at, 1 + (ratio - 1) * mix, 255)
            layer(canvas, o, otherAt, 1 / ratio + (1 - 1 / ratio) * mix, (255 * mix).toInt())
        }
        ask()
        drawEdges(canvas)
        if (o != null && mix > .5f) drawBand(canvas, o, otherAt) else drawBand(canvas, plan, at)
        drawHandle(canvas)
    }

    /** The height of the text of a month that stays at the top. */
    private val rest get() = roof + ui.dp(27).toFloat()
    private fun baseline(p: Plan, g: Int, scroll: Float) = p.topOf(g) - scroll + heading - ui.dp(15)

    /** The month that stays at the top, or -1 if the first one is still on its way there. */
    private fun staying(p: Plan, scroll: Float): Int {
        if (p.count == 0) return -1
        val g = p.groupAt(scroll + rest - heading + ui.dp(15))
        return if (baseline(p, g, scroll) < rest) g else -1
    }

    private fun drawBand(canvas: Canvas, p: Plan, scroll: Float) {
        val g = staying(p, scroll)
        val bottom = (if (g < 0) above else roof + band).toFloat()
        if (bottom == 0f) return
        fill.color = ui.surface
        canvas.drawRect(0f, 0f, width.toFloat(), bottom, fill)
        if (g < 0) return
        canvas.save()
        canvas.clipRect(0f, roof.toFloat(), width.toFloat(), height.toFloat())
        // The next month pushes this one away.
        val next = if (g + 1 < counts.size) baseline(p, g + 1, scroll) else Float.MAX_VALUE
        drawMonth(canvas, g, min(rest, next - band), 255)
        if (next < bottom + ui.dp(20)) drawMonth(canvas, g + 1, next, 255)
        canvas.restore()
    }

    private fun drawMonth(canvas: Canvas, g: Int, y: Float, alpha: Int) {
        title.alpha = alpha
        number.alpha = alpha
        canvas.drawText(labels[g], ui.dp(14).toFloat(), y, title)
        canvas.drawText("%,d".format(counts[g]), (width - ui.dp(14)).toFloat(), y, number)
    }

    private fun layer(canvas: Canvas, p: Plan, scroll: Float, scale: Float, alpha: Int) {
        if (p.count == 0 || alpha == 0) return
        canvas.save()
        canvas.scale(scale, scale, pivotX, pivotY)
        val y0 = scroll + pivotY - pivotY / scale
        val y1 = scroll + pivotY + (height - pivotY) / scale
        for (g in p.groupAt(y0)..p.groupAt(y1)) {
            val y = p.topOf(g) - scroll
            if (y < height / scale + pivotY && y + heading > y0 - scroll) {
                drawMonth(canvas, g, y + heading - ui.dp(15), alpha)
            }
        }
        var i = p.firstFrom(y0)
        var g = p.groupOf(min(i, p.count - 1))
        while (i < p.count) {
            val y = p.top(i)
            if (y > y1) break
            val end = if (g + 1 < counts.size) p.startOf(g + 1) else p.count
            val row = min(end, i + p.columns)
            var x = 0f
            while (i < row) {
                target.set(x, y - scroll, x + p.tile, y - scroll + p.tile)
                drawTile(canvas, photos[i], alpha, p.columns)
                x += p.step
                i++
            }
            if (i == end) g++
        }
        canvas.restore()
    }

    private fun drawTile(canvas: Canvas, p: Photo, alpha: Int, columns: Int) {
        visible += p
        if (p.key == hole) return
        val chosen = p.key in selection
        whole.set(target)
        if (chosen) target.inset(target.width() * .08f, target.width() * .08f)
        val pic = thumbs.get(p, columns >= SMALL_FROM)
        val age = if (pic == null) 0 else SystemClock.uptimeMillis() - pic.at
        if (pic == null || age < FADE) {
            fill.color = blank(p, ui)
            fill.alpha = alpha
            canvas.drawRect(target, fill)
        }
        if (pic != null) {
            picture.alpha = if (age < FADE) (alpha * age / FADE).toInt() else alpha
            if (age < FADE) postInvalidateOnAnimation()
            crop(pic.bitmap, target, source)
            canvas.drawBitmap(pic.bitmap, source, target, picture)
        }
        if (columns < SMALL_FROM) {
            val edge = ui.dp(6)
            small.alpha = alpha
            if (p.video) {
                val text = time(p.seconds)
                canvas.drawText(text, target.right - small.measureText(text) - edge, target.bottom - edge, small)
            }
            if (p.remote == null && store.synced != 0L) {
                val size = ui.dp(14)
                phoneOnly.alpha = alpha * 4 / 5
                phoneOnly.setBounds(target.left.toInt() + edge, target.bottom.toInt() - edge - size, target.left.toInt() + edge + size, target.bottom.toInt() - edge)
                phoneOnly.draw(canvas)
            }
        }
        if (chosen) {
            val round = ui.dp(if (columns < SMALL_FROM) 10 else 5).toFloat()
            // Covering the corners is cheaper than cutting them off each picture.
            fill.color = ui.surface
            canvas.drawDoubleRoundRect(whole, 0f, 0f, target, round, round, fill)
            outline.clearShadowLayer()
            outline.color = ui.accent
            outline.strokeWidth = ui.dp(if (columns < SMALL_FROM) 3 else 2).toFloat()
            canvas.drawRoundRect(target, round, round, outline)
            val r = min(ui.dp(12).toFloat(), target.width() * .22f)
            val x = target.left + r + r / 3
            val y = target.top + r + r / 3
            fill.color = ui.accent
            canvas.drawCircle(x, y, r, fill)
            val s = r * .72f
            tick.setBounds((x - s).toInt(), (y - s).toInt(), (x + s).toInt(), (y + s).toInt())
            tick.setTint(ui.onAccent)
            tick.draw(canvas)
        } else if (selection.isNotEmpty() && columns < SMALL_FROM) {
            val r = ui.dp(9).toFloat()
            outline.color = Color.WHITE
            outline.strokeWidth = ui.dp(2).toFloat()
            outline.setShadowLayer(ui.dp(2).toFloat(), 0f, 0f, Color.argb(150, 0, 0, 0))
            canvas.drawCircle(target.left + r + ui.dp(7), target.top + r + ui.dp(7), r, outline)
        }
    }

    /** Asks for what is on the screen, then for the next screen in the direction of travel. */
    private fun ask() {
        val p = plan
        val list = ArrayList(visible)
        if (other == null && p.count > 0 && !scrubbing) {
            val ahead = if (direction > 0) p.firstFrom(at + height) else p.firstFrom(max(0f, at - height))
            val rows = (height / p.step).toInt() + 1
            for (i in ahead until min(p.count, ahead + rows * p.columns)) list += photos[i]
        }
        if (list == lastWanted) return
        lastWanted = list
        thumbs.want(this, list, (other ?: p).columns >= SMALL_FROM)
    }

    private fun drawEdges(canvas: Canvas) {
        var again = false
        if (!topEdge.isFinished) again = topEdge.draw(canvas)
        if (!bottomEdge.isFinished) {
            canvas.save()
            canvas.rotate(180f, width / 2f, height / 2f)
            again = bottomEdge.draw(canvas) || again
            canvas.restore()
        }
        if (again) postInvalidateOnAnimation()
    }

    // ------------------------------------------------------------ jumping to a date

    private var scrubbing = false
    private var moved = 0L
    private var label = ""

    private fun long() = limit(plan) > height * 2
    private fun handleTop() = roof + band + ui.dp(32)
    private fun handleY() = handleTop() + at / max(1f, limit(plan)) * (height - handleTop() - ui.dp(32))

    private fun drawHandle(canvas: Canvas) {
        if (!long() || other != null) return
        val idle = SystemClock.uptimeMillis() - moved
        val alpha = if (scrubbing || idle < 1200) 1f else 1 - (idle - 1200) / 250f
        if (alpha <= 0) return
        val y = handleY()
        val w = width.toFloat()
        fill.color = if (scrubbing) ui.accent else ui.raised
        fill.alpha = (alpha * 255).toInt()
        fill.setShadowLayer(ui.dp(3).toFloat(), 0f, 0f, Color.argb((70 * alpha).toInt(), 0, 0, 0))
        target.set(w - ui.dp(22), y - ui.dp(24), w + ui.dp(12), y + ui.dp(24))
        canvas.drawRoundRect(target, ui.dp(12).toFloat(), ui.dp(12).toFloat(), fill)
        fill.clearShadowLayer()
        fill.color = if (scrubbing) ui.onAccent else ui.muted
        fill.alpha = (alpha * 255).toInt()
        for (d in intArrayOf(-4, 4)) canvas.drawRect(w - ui.dp(15), y + ui.dp(d) - ui.dp(1), w - ui.dp(6), y + ui.dp(d) + ui.dp(1), fill)
        if (scrubbing) {
            val width = title.measureText(label) + ui.dp(28)
            target.set(w - ui.dp(40) - width, y - ui.dp(20), w - ui.dp(40), y + ui.dp(20))
            fill.color = ui.accent
            canvas.drawRoundRect(target, ui.dp(20).toFloat(), ui.dp(20).toFloat(), fill)
            title.color = ui.onAccent
            canvas.drawText(label, target.left + ui.dp(14), y + ui.dp(6), title)
            title.color = ui.ink
        } else if (idle >= 1200) postInvalidateOnAnimation() else postInvalidateDelayed(1200 - idle)
    }

    private fun scrub(y: Float) {
        at = ((y - handleTop()) / (height - handleTop() - ui.dp(32))).coerceIn(0f, 1f) * limit(plan)
        val now = labels[max(0, staying(plan, at))]
        if (now != label) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        label = now
        moved = SystemClock.uptimeMillis()
        invalidate()
    }

    // ------------------------------------------------------------ touch

    private val scales = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            settle?.end()
            scroller.forceFinished(true)
            stretch = 1f
            pivotX = d.focusX
            pivotY = d.focusY
            return plan.count > 0
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            stretch *= d.scaleFactor
            pinch()
            return true
        }

        override fun onScaleEnd(d: ScaleGestureDetector) {
            if (other == null) return
            val goal = if (mix > .3f) 1f else 0f
            settle = ValueAnimator.ofFloat(mix, goal).apply {
                duration = (220 * abs(goal - mix)).toLong() + 60
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    mix = it.animatedValue as Float
                    if (it.animatedFraction == 1f) {
                        if (goal == 1f) accept()
                        other = null
                    }
                    invalidate()
                }
                start()
            }
        }
    })

    private fun pinch() {
        val now = COLUMNS.indexOf(plan.columns).coerceAtLeast(0)
        val next = COLUMNS.getOrNull(if (stretch > 1) now - 1 else now + 1)
        if (next == null) {
            other = null
            return invalidate()
        }
        if (other?.columns != next) {
            val o = make(next)
            val i = plan.nearest(pivotX, at + pivotY)
            val y = plan.top(i) + plan.tile / 2 - at
            otherAt = (o.top(i) + o.tile / 2 - y).coerceIn(0f, limit(o))
            other = o
        }
        val whole = ln(max(next, plan.columns).toFloat() / min(next, plan.columns))
        mix = (abs(ln(stretch)) / whole).coerceIn(0f, 1f)
        if (mix == 1f) {
            accept()
            stretch = 1f
        }
        invalidate()
    }

    private fun accept() {
        val o = other ?: return
        plan = o
        at = otherAt
        store.columns = o.columns
        other = null
        mix = 0f
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            stopped = !scroller.isFinished
            scroller.forceFinished(true)
            return true
        }

        override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
            val want = at + dy
            at = want.coerceIn(0f, limit(plan))
            if (want < 0) topEdge.onPull(-want / height, b.x / width)
            if (want > limit(plan)) bottomEdge.onPull((want - limit(plan)) / height, 1 - b.x / width)
            travelled(dy)
            return true
        }

        override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
            scroller.fling(0, at.toInt(), 0, -vy.toInt(), 0, 0, 0, limit(plan).toInt())
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val i = tileAt(e)
            if (stopped) return true   // the tap only stopped the movement
            if (i < 0) {
                if (selection.isNotEmpty()) toggleMonth(monthAt(e.y))
                return true
            }
            if (selection.isEmpty()) onOpen?.invoke(i) else toggle(i)
            performClick()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            val i = tileAt(e)
            if (i < 0 || scales.isInProgress) return
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            toggle(i)
        }
    })

    private var stopped = false
    private var pinched = false

    private fun inBand(y: Float) = y < roof + band && staying(plan, at) >= 0
    private fun tileAt(e: MotionEvent) = if (inBand(e.y)) -1 else plan.indexAt(e.x, at + e.y)

    /** The month whose heading is at this height of the screen, or -1. */
    private fun monthAt(y: Float): Int {
        if (plan.count == 0) return -1
        if (inBand(y)) {
            val g = staying(plan, at)
            return if (g + 1 < counts.size && y > baseline(plan, g + 1, at) - ui.dp(22)) g + 1 else g
        }
        val g = plan.groupAt(at + y)
        return if (at + y in plan.topOf(g)..plan.topOf(g) + heading) g else -1
    }

    private fun toggle(i: Int) {
        val p = photos[i]
        if (selection.remove(p.key) == null) selection[p.key] = p
        onSelection?.invoke()
        invalidate()
    }

    /** A tap on a heading while selecting takes the whole month, or leaves it out. */
    private fun toggleMonth(g: Int) {
        if (g < 0) return
        val month = photos.subList(plan.startOf(g), plan.startOf(g) + counts[g])
        if (month.all { it.key in selection }) month.forEach { selection.remove(it.key) } else month.forEach { selection[it.key] = it }
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        onSelection?.invoke()
        invalidate()
    }

    fun deselect() {
        if (selection.isEmpty()) return
        selection.clear()
        onSelection?.invoke()
        invalidate()
    }

    private fun travelled(dy: Float) {
        if (dy != 0f) direction = if (dy > 0) 1 else -1
        moved = SystemClock.uptimeMillis()
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pinched = false
                val near = e.x > width - ui.dp(36) && abs(e.y - handleY()) < ui.dp(36)
                if (long() && near && SystemClock.uptimeMillis() - moved < 1450) {
                    scroller.forceFinished(true)
                    scrubbing = true
                    label = ""
                    scrub(e.y)
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> if (scrubbing) { scrub(e.y); return true }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                topEdge.onRelease()
                bottomEdge.onRelease()
                if (scrubbing) {
                    scrubbing = false
                    moved = SystemClock.uptimeMillis()
                    invalidate()
                    return true
                }
            }
        }
        if (scrubbing) return true
        scales.onTouchEvent(e)
        if (scales.isInProgress && !pinched) {
            pinched = true
            val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
            gestures.onTouchEvent(cancel)
            cancel.recycle()
        }
        if (!pinched) gestures.onTouchEvent(e)
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        val before = at
        at = scroller.currY.toFloat().coerceIn(0f, limit(plan))
        if (scroller.isOverScrolled || at == before && !scroller.isFinished && (at == 0f || at == limit(plan))) {
            if (at == 0f && topEdge.isFinished) topEdge.onAbsorb(scroller.currVelocity.toInt())
            if (at > 0f && bottomEdge.isFinished) bottomEdge.onAbsorb(scroller.currVelocity.toInt())
            scroller.forceFinished(true)
        }
        travelled(at - before)
        postInvalidateOnAnimation()
    }

    companion object {
        val COLUMNS = listOf(2, 3, 4, 6, 9)
        private const val SMALL_FROM = 6
        private const val FADE = 120L
        private val MONTH = DateTimeFormatter.ofPattern("LLLL yyyy", Locale.ENGLISH)

        fun time(seconds: Float): String {
            val s = Math.round(seconds)
            return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
        }

        /** What stands in for a picture that is not there yet: its average colour, or a quiet one if that is unknown. */
        fun blank(p: Photo, ui: Ui) = if (p.color == 0x808080) ui.high else p.color or (0xFF shl 24)

        /** The middle part of a picture that fills the target without distortion. */
        fun crop(b: Bitmap, target: RectF, out: Rect) {
            val scale = min(b.width / target.width(), b.height / target.height())
            val w = target.width() * scale
            val h = target.height() * scale
            out.set(((b.width - w) / 2).toInt(), ((b.height - h) / 2).toInt(), ((b.width + w) / 2).toInt(), ((b.height + h) / 2).toInt())
        }
    }
}
