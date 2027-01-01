package app.fgallery

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.LinearLayout
import app.fgallery.core.Album

/** The folders, with a field to find one by name. */
@SuppressLint("ViewConstructor")
class Albums(private val activity: Activity, private val ui: Ui, private val thumbs: Thumbs, buttons: List<View>, private val onOpen: (Album) -> Unit) : LinearLayout(activity) {
    private var all: List<Album> = emptyList()
    private var shown: List<Album> = emptyList()
    private var ambiguous: Set<String> = emptySet()
    private val find = ui.input(activity.getString(R.string.find_album)).apply {
        setCompoundDrawablesRelativeWithIntrinsicBounds(ui.icon(R.drawable.search, ui.muted), null, null, null)
        compoundDrawablePadding = ui.dp(10)
        setPadding(ui.dp(14), 0, ui.dp(48), 0)
    }
    private val clear = ui.iconButton(R.drawable.close, R.string.clear, ui.muted) { find.setText("") }.apply { visibility = GONE }
    private val none = ui.text(activity.getString(R.string.no_album), 15f, ui.muted).apply { gravity = Gravity.CENTER; visibility = GONE }
    private val cells = Cells()
    private val grid = GridView(activity).apply {
        adapter = cells
        numColumns = GridView.AUTO_FIT
        columnWidth = ui.dp(150)
        stretchMode = GridView.STRETCH_COLUMN_WIDTH
        horizontalSpacing = ui.dp(12)
        verticalSpacing = ui.dp(14)
        setPadding(ui.dp(14), ui.dp(6), ui.dp(14), ui.dp(16))
        clipToPadding = false
        isVerticalScrollBarEnabled = false
        setSelector(android.R.color.transparent)
        setOnItemClickListener { _, _, i, _ -> onOpen(shown[i]) }
    }
    private val redraw: () -> Unit = { grid.post { for (i in 0 until grid.childCount) (grid.getChildAt(i) as Cell).cover.invalidate() } }

    init {
        orientation = VERTICAL
        addView(ui.row().apply {
            setPadding(ui.dp(14), ui.dp(8), ui.dp(4), ui.dp(8))
            addView(FrameLayout(activity).apply {
                addView(find, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                addView(clear, FrameLayout.LayoutParams(ui.dp(48), ui.dp(48), Gravity.END or Gravity.CENTER_VERTICAL))
            }, LayoutParams(0, WRAP_CONTENT, 1f))
            buttons.forEach(::addView)
        })
        addView(FrameLayout(activity).apply {
            addView(grid, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(none, FrameLayout.LayoutParams(MATCH_PARENT, ui.dp(160)))
        }, LayoutParams(MATCH_PARENT, 0, 1f))
        find.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable) = filter()
            override fun beforeTextChanged(s: CharSequence, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence, a: Int, b: Int, c: Int) = Unit
        })
    }

    /** Room for the system's bar below the last album, where nothing else covers it. */
    var below = 0
        set(v) { field = v; grid.setPadding(ui.dp(14), ui.dp(6), ui.dp(14), ui.dp(16) + v) }

    fun show(albums: List<Album>) {
        all = albums
        ambiguous = albums.groupBy { it.name.lowercase() }.filterValues { it.size > 1 }.keys
        filter()
    }

    private fun filter() {
        clear.visibility = if (find.text.isEmpty()) GONE else VISIBLE
        val words = find.text.toString().trim().lowercase()
        shown = all.filter { words in it.path.lowercase() }
        none.visibility = if (shown.isEmpty() && words != "") VISIBLE else GONE
        cells.notifyDataSetChanged()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        thumbs.listeners += redraw
    }

    override fun onDetachedFromWindow() {
        thumbs.listeners -= redraw
        thumbs.forget(this)
        super.onDetachedFromWindow()
    }

    private fun ask() {
        val first = grid.firstVisiblePosition
        thumbs.want(this, shown.subList(first.coerceIn(0, shown.size), (first + 16).coerceIn(0, shown.size)).map { it.photos[0] })
    }

    private inner class Cells : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(i: Int) = shown[i]
        override fun getItemId(i: Int) = shown[i].path.hashCode().toLong()
        override fun getView(i: Int, old: View?, parent: ViewGroup) = (old as Cell? ?: Cell()).apply { show(shown[i]) }
    }

    private inner class Cell : LinearLayout(activity) {
        val cover = Cover()
        private val name = ui.text("", 15f, ui.ink, bold = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        private val detail = ui.text("", 13f, ui.muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.MIDDLE }

        init {
            orientation = VERTICAL
            addView(cover, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(name, ui.spaced(7))
            addView(detail)
        }

        fun show(album: Album) {
            cover.album = album
            cover.invalidate()
            name.text = album.name.ifEmpty { activity.getString(R.string.top_folder) }
            val parent = album.path.substringBeforeLast('/', "")
            detail.text = listOfNotNull("%,d".format(album.photos.size), parent.takeIf { it != "" && album.name.lowercase() in ambiguous }).joinToString(" · ")
        }
    }

    private inner class Cover : View(activity) {
        var album: Album? = null
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val source = Rect()
        private val area = RectF()
        private val corners = Path()

        override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), MeasureSpec.getSize(w))
        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            area.set(0f, 0f, w.toFloat(), h.toFloat())
            corners.rewind()
            corners.addRoundRect(area, ui.dp(14).toFloat(), ui.dp(14).toFloat(), Path.Direction.CW)
        }

        override fun onDraw(canvas: Canvas) {
            val photo = album?.photos?.firstOrNull() ?: return
            canvas.clipPath(corners)
            canvas.drawColor(PhotoGrid.blank(photo, ui))
            val pic = thumbs.get(photo) ?: return ask()
            PhotoGrid.crop(pic.bitmap, area, source)
            canvas.drawBitmap(pic.bitmap, source, area, paint)
        }
    }
}
