package app.fgallery

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import app.fgallery.core.Crop
import app.fgallery.core.Photo
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Crop and rotate, over the whole screen. */
@SuppressLint("ViewConstructor")
class Editor(activity: Activity, private val ui: Ui) : FrameLayout(activity) {
    var onSave: (Photo, Crop) -> Unit = { _, _ -> }
    var onClosed: () -> Unit = {}
    val open get() = visibility == VISIBLE

    private var photo: Photo? = null
    private var picture: Bitmap? = null
    private var crop = Crop()
    private var turning = 1f    // 0 to 1 while the picture turns
    private var saving = false
    private var mover: ValueAnimator? = null

    private val stage = Stage()
    private val save = ui.flat(activity.getString(R.string.save), Color.WHITE) { save() }
    private val bottom = ui.row().apply {
        addView(ui.flat(activity.getString(R.string.cancel), Color.WHITE) { leave() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addView(ui.iconButton(R.drawable.rotate, R.string.rotate, Color.WHITE) { turn() }, LinearLayout.LayoutParams(ui.dp(72), ui.dp(56)))
        addView(save, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    init {
        visibility = GONE
        setBackgroundColor(Color.BLACK)
        isClickable = true      // nothing behind this may be touched
        addView(stage, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(bottom, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            bottom.setPadding(bars.left, 0, bars.right, bars.bottom + ui.dp(4))
            stage.setPadding(bars.left + ui.dp(28), bars.top + ui.dp(20), bars.right + ui.dp(28), bars.bottom + ui.dp(84))
            insets
        }
    }

    fun show(p: Photo, sharp: Bitmap) {
        photo = p
        picture = sharp
        crop = Crop()
        turning = 1f
        alpha = 0f
        visibility = VISIBLE
        animate().alpha(1f).setDuration(150).start()
        setSaving(false)
    }

    fun close() {
        mover?.cancel()
        animate().cancel()
        visibility = GONE
        photo = null
        picture = null
        onClosed()
    }

    /** "Cancel" and "back". A save that has begun is not given up. */
    fun leave() { if (!saving) close() }

    /** Back to editing after a save that did not work. */
    fun setSaving(on: Boolean) {
        saving = on
        save.text = context.getString(if (on) R.string.saving else R.string.save)
        refresh()
    }

    private fun save() {
        val p = photo ?: return
        if (saving || !crop.changed) return
        setSaving(true)
        onSave(p, crop)
    }

    private fun turn() {
        if (saving) return
        mover?.end()
        crop = crop.turn()
        mover = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { turning = it.animatedValue as Float; stage.invalidate() }
            start()
        }
        refresh()
    }

    private fun refresh() {
        save.alpha = if (crop.changed || saving) 1f else .4f
        stage.invalidate()
    }

    private inner class Stage : View(context) {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val shade = Paint().apply { color = Color.argb(160, 0, 0, 0) }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.STROKE }
        private val frame = RectF()     // the whole picture on the screen
        private val kept = RectF()
        private val reach = ui.dp(30).toFloat()
        private var edges = -1          // what the finger holds: -1 is nothing, 0 the inside
        private var lastX = 0f
        private var lastY = 0f

        /** How large the picture is drawn after this many quarter turns. */
        private fun scale(turns: Int): Float {
            val b = picture ?: return 1f
            val w = if (turns % 2 == 0) b.width else b.height
            val h = if (turns % 2 == 0) b.height else b.width
            return min((width - paddingLeft - paddingRight).toFloat() / w, (height - paddingTop - paddingBottom).toFloat() / h)
        }

        private fun place() {
            val b = picture ?: return
            val s = scale(crop.turns)
            val w = s * if (crop.turns % 2 == 0) b.width else b.height
            val h = s * if (crop.turns % 2 == 0) b.height else b.width
            val x = (paddingLeft + width - paddingRight) / 2f
            val y = (paddingTop + height - paddingBottom) / 2f
            frame.set(x - w / 2, y - h / 2, x + w / 2, y + h / 2)
            kept.set(frame.left + crop.left * w, frame.top + crop.top * h, frame.left + crop.right * w, frame.top + crop.bottom * h)
        }

        override fun onDraw(canvas: Canvas) {
            val b = picture ?: return
            place()
            val s = scale(crop.turns + 3) + (scale(crop.turns) - scale(crop.turns + 3)) * turning
            canvas.save()
            canvas.translate(frame.centerX(), frame.centerY())
            canvas.rotate(90f * (crop.turns - 1 + turning))
            canvas.drawBitmap(b, null, RectF(-b.width * s / 2, -b.height * s / 2, b.width * s / 2, b.height * s / 2), paint)
            canvas.restore()
            if (turning < 1) return
            canvas.drawRect(frame.left, frame.top, frame.right, kept.top, shade)
            canvas.drawRect(frame.left, kept.bottom, frame.right, frame.bottom, shade)
            canvas.drawRect(frame.left, kept.top, kept.left, kept.bottom, shade)
            canvas.drawRect(kept.right, kept.top, frame.right, kept.bottom, shade)
            line.strokeWidth = ui.dp(1).toFloat()
            line.alpha = 255
            canvas.drawRect(kept, line)
            if (edges >= 0) {
                line.alpha = 120
                for (i in 1..2) {
                    val x = kept.left + kept.width() * i / 3
                    val y = kept.top + kept.height() * i / 3
                    canvas.drawLine(x, kept.top, x, kept.bottom, line)
                    canvas.drawLine(kept.left, y, kept.right, y, line)
                }
                line.alpha = 255
            }
            // Corners to take hold of.
            line.strokeWidth = ui.dp(4).toFloat()
            val long = min(ui.dp(22).toFloat(), min(kept.width(), kept.height()) / 2)
            val o = line.strokeWidth / 2
            for ((x, dx) in listOf(kept.left - o to 1, kept.right + o to -1)) for ((y, dy) in listOf(kept.top - o to 1, kept.bottom + o to -1)) {
                canvas.drawLine(x - dx * o, y, x + dx * long, y, line)
                canvas.drawLine(x, y - dy * o, x, y + dy * long, line)
            }
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            // Dragging an edge near the side of the screen must not count as "back". Android allows this for a part of the height.
            val h = ui.dp(190)
            val middle = (paddingTop + height - paddingBottom) / 2
            systemGestureExclusionRects = listOf(Rect(0, middle - h / 2, width, middle + h / 2))
        }

        private fun hold(x: Float, y: Float): Int {
            if (x < kept.left - reach || x > kept.right + reach || y < kept.top - reach || y > kept.bottom + reach) return -1
            var e = 0
            // In a small crop both edges are near: the nearer one counts, and the middle moves it.
            val across = min(reach, kept.width() / 3)
            val down = min(reach, kept.height() / 3)
            if (x < kept.left + across) e = e or Crop.LEFT else if (x > kept.right - across) e = e or Crop.RIGHT
            if (y < kept.top + down) e = e or Crop.TOP else if (y > kept.bottom - down) e = e or Crop.BOTTOM
            return e
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (saving) return true
                    mover?.end()
                    place()
                    edges = hold(e.x, e.y)
                    lastX = e.x
                    lastY = e.y
                }
                MotionEvent.ACTION_MOVE -> if (edges >= 0 && !saving) {
                    val least = ui.dp(56)
                    crop = crop.drag(edges, (e.x - lastX) / frame.width(), (e.y - lastY) / frame.height(), min(1f, least / frame.width()), min(1f, least / frame.height()))
                    lastX = e.x
                    lastY = e.y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> edges = -1
            }
            refresh()
            return true
        }
    }
}
