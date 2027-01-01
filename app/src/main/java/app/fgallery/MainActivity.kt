package app.fgallery

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import app.fgallery.core.Album
import app.fgallery.core.Photo
import app.fgallery.core.S3
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val ui by lazy { Ui(this) }
    private val gallery by lazy { Gallery.get(this) }
    private val store by lazy { gallery.store }
    private val originals by lazy { Originals(applicationContext, store) }
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private lateinit var body: FrameLayout
    private lateinit var tabs: List<android.widget.TextView>
    private lateinit var bar: LinearLayout
    private lateinit var viewer: Viewer
    private lateinit var actions: LinearLayout
    private var normalActions: List<View> = emptyList()
    private var trashActions: List<View> = emptyList()
    private lateinit var editor: Editor
    private lateinit var counter: android.widget.TextView
    private lateinit var notice: LinearLayout
    private lateinit var blank: FrameLayout     // says why a page is empty
    private var blankText: String? = null
    private lateinit var strip: LinearLayout    // progress, above the tabs
    private lateinit var stripText: android.widget.TextView
    private lateinit var stripBar: View
    private val photosGrid by lazy { grid() }
    private val albumGrid by lazy { grid() }
    private val favouritesGrid by lazy { grid() }
    private val photosPage by lazy { titled(photosGrid, R.string.tab_photos, ui.iconButton(R.drawable.settings, R.string.settings, ui.muted) { openSettings() }) }
    private val favouritesPage by lazy { titled(favouritesGrid, R.string.tab_favourites) }
    private val albums by lazy {
        Albums(this, ui, gallery.thumbs, listOf(
            ui.iconButton(R.drawable.delete, R.string.trash, ui.muted) { go(Page.TRASH) },
            ui.iconButton(R.drawable.settings, R.string.settings, ui.muted) { openSettings() },
        ), ::openAlbum)
    }

    private enum class Page { PHOTOS, ALBUMS, FAVOURITES, ALBUM, SETTINGS, MISSING, TRASH, PICK }
    private var page = Page.PHOTOS
    private var album: String? = null
    private var albumList: List<Album> = emptyList()
    private var topInset = 0
    private var bottomInset = 0
    private var typing = false      // the keyboard is open
    private var settingsFrom = Page.PHOTOS
    private var backCallback: OnBackInvokedCallback? = null
    private var statusText: android.widget.TextView? = null
    private var backupText: android.widget.TextView? = null
    private var missingButton: View? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.setDecorFitsSystemWindows(false)
        window.isNavigationBarContrastEnforced = false
        body = FrameLayout(this)
        tabs = listOf(R.string.tab_photos to Page.PHOTOS, R.string.tab_albums to Page.ALBUMS, R.string.tab_favourites to Page.FAVOURITES).map { (name, target) ->
            ui.tab(getString(name)) {
                if (page == target) currentGrid()?.toTop() else go(target)
            }
        }
        bar = LinearLayout(this).apply {
            setBackgroundColor(ui.raised)
            tabs.forEach { addView(it, LinearLayout.LayoutParams(0, ui.dp(BAR), 1f)) }
        }
        blank = FrameLayout(this).apply { visibility = View.GONE }
        stripText = ui.text("", 12f, ui.muted).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(ui.dp(14), 0, ui.dp(14), 0) }
        stripBar = View(this).apply { setBackgroundColor(ui.accent); pivotX = 0f }
        strip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.raised)
            visibility = View.GONE
            addView(FrameLayout(this@MainActivity).apply {
                setBackgroundColor(ui.high)
                addView(stripBar, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }, LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(3)))
            addView(stripText, LinearLayout.LayoutParams(MATCH_PARENT, ui.dp(STRIP - 3)))
        }
        notice = LinearLayout(this).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        counter = ui.text("", 16f, ui.ink, bold = true)
        actions = ui.row().apply {
            setBackgroundColor(ui.raised)
            visibility = View.GONE
            addView(ui.iconButton(R.drawable.close, R.string.close) { currentGrid()?.deselect() })
            addView(counter, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = ui.dp(8) })
            val normal = listOf(
                ui.iconButton(R.drawable.heart, R.string.favourite) { favouriteSelected() },
                ui.iconButton(R.drawable.share, R.string.share) { share(selected()) },
                ui.iconButton(R.drawable.move, R.string.move_or_copy) { pickAlbum() },
                ui.iconButton(R.drawable.delete, R.string.delete) { trash(selected()) },
            )
            val inTrash = listOf(
                ui.iconButton(R.drawable.restore, R.string.restore) { restore(selected()) },
                ui.iconButton(R.drawable.delete, R.string.erase) { erase(selected()) },
            )
            (normal + inTrash).forEach(::addView)
            normalActions = normal
            trashActions = inTrash
        }
        viewer = Viewer(this, ui, gallery, originals).apply {
            tileOf = { p -> currentGrid()?.place(p.key) }
            onHole = { p -> currentGrid()?.hole = p?.key }
            onClosed = { lightBars(); updateBack(); placeNotice() }
            onShare = { share(listOf(it)) }
            onDelete = { if (page == Page.TRASH) erase(listOf(it)) else trash(listOf(it)) }
            onRestore = { restore(listOf(it)) }
            onEdit = { p, picture -> if (mayChangeFiles()) { editor.show(p, picture); updateBack() } }
        }
        editor = Editor(this, ui).apply {
            onSave = ::saveEdited
            onClosed = { updateBack(); placeNotice() }
        }
        val screen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(FrameLayout(this@MainActivity).apply {
                addView(body, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addView(blank, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addView(actions, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
            }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(strip)
            addView(bar)
        }
        val root = FrameLayout(this).apply {
            addView(screen)
            addView(viewer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(editor, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(notice, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))
        }
        screen.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsets.Type.ime()).bottom
            topInset = bars.top
            bottomInset = bars.bottom
            placeNotice()
            bar.setPadding(0, 0, 0, bars.bottom)
            typing = keyboard > bars.bottom
            screen.setPadding(bars.left, 0, bars.right, if (typing) keyboard else 0)
            actions.setPadding(ui.dp(4), bars.top, ui.dp(4), 0)
            applyInset()
            insets
        }
        setContentView(root)
        gallery.onChange = ::changed
        gallery.onStatus = ::statusChanged
        gallery.onProblem = { n -> ui.toast(getString(R.string.left_alone, "%,d".format(n))) }
        gallery.photos?.let { changed() }
        go(Page.PHOTOS)
        lightBars()
        if (!gallery.mayRead()) askPermission()
    }

    private fun grid() = PhotoGrid(this, ui, gallery.thumbs, store).apply {
        setBackgroundColor(ui.surface)
        onOpen = { i -> viewer.show(photos, i, place(photos[i].key), page == Page.TRASH); darkBars(); updateBack(); placeNotice() }
        onSelection = ::selectionChanged
    }

    /** Photos below a title that scrolls away with them. */
    private fun titled(grid: PhotoGrid, name: Int, button: View? = null): FrameLayout {
        val height = ui.dp(56)
        val row = ui.row().apply {
            setPadding(ui.dp(14), 0, ui.dp(4), 0)
            addView(ui.text(getString(name), 24f, ui.ink, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            button?.let(::addView)
        }
        grid.lead = height
        grid.onMoved = { at, seen ->
            row.translationY = -minOf(at, height.toFloat())
            row.alpha = seen
            row.visibility = if (at < height && seen > 0) View.VISIBLE else View.INVISIBLE
        }
        return FrameLayout(this).apply {
            addView(grid, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            addView(FrameLayout(this@MainActivity).apply { addView(row, FrameLayout.LayoutParams(MATCH_PARENT, height)) }, FrameLayout.LayoutParams(MATCH_PARENT, height))
        }
    }

    private fun currentGrid() = when (page) {
        Page.PHOTOS -> photosGrid
        Page.FAVOURITES -> favouritesGrid
        Page.ALBUM, Page.MISSING, Page.TRASH -> albumGrid
        else -> null
    }

    private fun applyInset() {
        photosGrid.above = topInset
        favouritesGrid.above = topInset
        if (page == Page.ALBUMS) albums.setPadding(0, topInset, 0, 0)
        for (p in listOf(photosPage, favouritesPage)) p.getChildAt(1).run { layoutParams = (layoutParams as FrameLayout.LayoutParams).apply { topMargin = topInset } }
        // Another tab would give up the choice of an album.
        bar.visibility = if (typing || page == Page.PICK) View.GONE else View.VISIBLE
        showStrip()
        if (page == Page.PICK) picker?.below = if (typing) 0 else bottomInset
        if (page in listOf(Page.ALBUM, Page.SETTINGS, Page.MISSING, Page.TRASH, Page.PICK)) body.getChildAt(0)?.setPadding(0, topInset, 0, 0)
    }

    override fun onStart() {
        super.onStart()
        gallery.refresh()
        gallery.syncIfOld()
    }

    override fun onStop() {
        viewer.pause()
        super.onStop()
    }

    override fun onDestroy() {
        gallery.onChange = null
        gallery.onStatus = null
        gallery.onProblem = null
        main.removeCallbacksAndMessages(null)
        viewer.destroy()
        worker.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------ content

    private fun changed() {
        val all = gallery.photos ?: return
        albumList = Album.of(all)
        val hidden = store.hidden
        photosGrid.show(if (hidden.isEmpty()) all else all.filter { p -> p.copies.any { it.album !in hidden } })
        if (page == Page.ALBUMS) albums.show(albumList)
        if (page == Page.FAVOURITES) favouritesGrid.show(all.filter { it in store.favourites })
        if (page == Page.MISSING) showMissing()
        if (page == Page.TRASH) showTrash()
        if (page == Page.ALBUM) albumList.find { it.path == album }?.let { albumGrid.show(it.photos) } ?: go(Page.ALBUMS)
        currentGrid()?.let { viewer.update(it.photos) }
        showStatus()
        showNotice()
    }

    private fun go(target: Page) {
        currentGrid()?.deselect()
        hideKeyboard()
        page = target
        statusText = null
        backupText = null
        val selected = when (if (target == Page.SETTINGS || target == Page.MISSING) settingsFrom else target) { Page.PHOTOS -> 0; Page.FAVOURITES -> 2; else -> 1 }
        val icons = listOf(R.drawable.photos, R.drawable.albums, if (selected == 2) R.drawable.heart_full else R.drawable.heart)
        tabs.forEachIndexed { i, t -> ui.mark(t, icons[i], i == selected) }
        body.removeAllViews()
        body.addView(when (target) {
            Page.PHOTOS -> photosPage
            Page.FAVOURITES -> favouritesPage
            Page.ALBUMS -> albums
            Page.ALBUM -> albumPage()
            Page.SETTINGS -> settingsPage()
            Page.MISSING -> missingPage()
            Page.TRASH -> trashPage()
            Page.PICK -> pickPage()
        }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        applyInset()
        val all = gallery.photos
        if (all != null) when (target) {
            Page.ALBUMS -> albums.show(albumList)
            Page.FAVOURITES -> favouritesGrid.show(all.filter { it in store.favourites })
            else -> Unit
        }
        body.getChildAt(0).run { alpha = 0f; animate().alpha(1f).setDuration(120).start() }
        showNotice()
        updateBack()
    }

    private fun header(name: String, back: () -> Unit) = ui.row().apply {
        setPadding(ui.dp(4), ui.dp(4), ui.dp(14), ui.dp(4))
        addView(ui.iconButton(R.drawable.back, R.string.back) { back() })
        addView(ui.text(name, 19f, ui.ink, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(ui.dp(6), 0, ui.dp(8), 0) },
            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
    }

    private fun openAlbum(a: Album) {
        album = a.path
        (albumGrid.parent as? android.view.ViewGroup)?.removeView(albumGrid)
        albumGrid.show(emptyList())
        albumGrid.show(a.photos)
        go(Page.ALBUM)
    }

    private fun albumPage(): View {
        val path = album!!
        (albumGrid.parent as? android.view.ViewGroup)?.removeView(albumGrid)
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.surface)
            addView(header(path.substringAfterLast('/').ifEmpty { getString(R.string.top_folder) }) { go(Page.ALBUMS) }.apply {
                addView(Switch(this@MainActivity).apply {
                    text = getString(R.string.show_in_photos)
                    setTextColor(ui.muted)
                    textSize = 13f
                    switchPadding = ui.dp(8)
                    isChecked = path !in store.hidden
                    setOnCheckedChangeListener { _, on ->
                        store.hidden = if (on) store.hidden - path else store.hidden + path
                        changed()
                    }
                })
            })
            addView(albumGrid, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
    }

    /** What is only on the phone, and why. */
    private fun missingPage(): View {
        (albumGrid.parent as? android.view.ViewGroup)?.removeView(albumGrid)
        albumGrid.show(emptyList())
        showMissing()
        val m = gallery.missing
        val lines = listOf(R.string.missing_fresh to m.fresh, R.string.missing_moved to m.moved, R.string.missing_changed to m.changed)
            .filter { it.second.isNotEmpty() }.joinToString("\n") { (text, some) -> getString(text, "%,d".format(some.size)) }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.surface)
            addView(header(getString(R.string.missing_title)) { go(Page.SETTINGS) })
            addView(ui.text(lines, 14f, ui.muted).apply { setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(4)) })
            addView(albumGrid, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
    }

    private fun showMissing() = albumGrid.show(gallery.missing.all.sortedByDescending { it.taken })

    private fun placeNotice() {
        if (!::bar.isInitialized) return
        showNotice()
        val room = bottomInset + ui.dp(if (viewer.open) 64 else BAR + 14 + if (strip.visibility == View.VISIBLE) STRIP else 0)
        val p = notice.layoutParams as FrameLayout.LayoutParams
        if (p.bottomMargin != room || p.leftMargin == 0) notice.layoutParams = p.apply { setMargins(ui.dp(14), 0, ui.dp(14), room) }
    }

    /** Progress gets a place of its own, so that it never covers photos. */
    private fun showStrip() {
        val s = gallery.status
        val on = page != Page.PICK && !typing && (s.step == Gallery.Step.PACKS || s.step == Gallery.Step.MAKING)
        if (on) {
            stripText.text = describe(s)
            stripBar.scaleX = s.done / maxOf(1, s.total).toFloat()
        }
        val visible = if (on) View.VISIBLE else View.GONE
        if (strip.visibility != visible) {
            strip.visibility = visible
            placeNotice()
        }
    }

    /** What a page says when it has nothing to show. */
    private fun showBlank() {
        val s = gallery.status
        val first = store.synced == 0L
        val nothing = if (page == Page.ALBUMS) albumList.isEmpty() else currentGrid()?.photos?.isEmpty() == true
        var icon = R.drawable.photos
        val buttons = ArrayList<Pair<Int, () -> Unit>>()
        val message = when {
            !nothing || gallery.photos == null -> null
            page == Page.TRASH -> { icon = R.drawable.delete; getString(R.string.trash_empty) }
            page == Page.FAVOURITES -> { icon = R.drawable.heart; getString(R.string.empty_favourites) }
            page != Page.PHOTOS && page != Page.ALBUMS -> null
            s.step == Gallery.Step.LISTING || s.step == Gallery.Step.INDEX -> describe(s)
            s.step == Gallery.Step.PACKS || s.step == Gallery.Step.MAKING -> getString(R.string.empty_photos)
            s.step == Gallery.Step.WIFI && first -> { buttons += R.string.use_mobile to { gallery.allowMobile() }; getString(R.string.status_wifi_first) }
            s.step == Gallery.Step.FAILED && first -> { buttons += R.string.settings to { openSettings() }; describe(s) }
            else -> {
                if (!gallery.mayRead()) buttons += R.string.allow_photos to { askPermission() }
                if (store.s3() == null) buttons += R.string.connect to { openSettings() }
                getString(if (gallery.mayRead() || !first) R.string.empty_photos else R.string.empty_start)
            }
        }
        blank.visibility = if (message == null) View.GONE else View.VISIBLE
        val text = message?.let { m -> "$page $m ${buttons.map { it.first }}" }
        if (text == blankText) return
        blankText = text
        blank.removeAllViews()
        if (message != null) blank.addView(ui.empty(icon, message, buttons.mapIndexed { i, (name, action) -> ui.button(getString(name), primary = i == 0, action = action) }),
            FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun showNotice() {
        showStrip()
        showBlank()
        notice.removeAllViews()
        news?.let { (text, undo) ->
            notice.orientation = LinearLayout.HORIZONTAL
            notice.visibility = View.VISIBLE
            notice.addView(ui.row().apply {
                background = ui.box(ui.ink, 12)
                elevation = ui.dp(4).toFloat()
                setPadding(ui.dp(16), ui.dp(4), ui.dp(6), ui.dp(4))
                minimumHeight = ui.dp(48)
                addView(ui.text(text, 14f, ui.surface), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                if (undo != null) addView(ui.flat(getString(R.string.undo), ui.surface) { say(null); undo() })
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            return
        }
        if (viewer.open) {
            notice.visibility = View.GONE
            return
        }
        // An empty page says this itself.
        val s = gallery.status
        val tab = page == Page.PHOTOS || page == Page.ALBUMS || page == Page.FAVOURITES
        val message = if (!tab || gallery.photos == null || blank.visibility == View.VISIBLE || store.synced != 0L) null else when (s.step) {
            Gallery.Step.WIFI -> getString(R.string.status_wifi_first)
            Gallery.Step.FAILED -> describe(s)
            else -> null
        }
        notice.orientation = LinearLayout.VERTICAL
        if (message != null) {
            notice.addView(ui.notice(message))
            if (s.step == Gallery.Step.WIFI) notice.addView(ui.button(getString(R.string.use_mobile), primary = true) { gallery.allowMobile() }, top(8))
        }
        notice.visibility = if (message == null) View.GONE else View.VISIBLE
    }

    private fun top(v: Int) = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = ui.dp(v) }

    private fun describe(s: Gallery.Status) = when (s.step) {
        Gallery.Step.NEVER -> getString(R.string.status_never)
        Gallery.Step.LISTING -> getString(R.string.status_listing)
        Gallery.Step.INDEX -> getString(R.string.status_index)
        Gallery.Step.PACKS -> getString(R.string.status_packs, s.done, s.total)
        Gallery.Step.MAKING -> getString(R.string.status_making, s.done, s.total)
        Gallery.Step.FAILED -> getString(R.string.status_failed, s.problem)
        Gallery.Step.WIFI -> getString(R.string.status_wifi)
        Gallery.Step.OK -> getString(R.string.status_ok, DateUtils.formatDateTime(this, store.synced, DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_DATE),
            "%,d".format(gallery.photos?.size ?: 0), "%,d".format(gallery.missing.all.size))
    }

    private fun describeBackup(): String {
        val alone = gallery.missing.all
        val size = ui.size(alone.sumOf { it.first.size })
        val s = gallery.backup.state
        return when {
            store.synced == 0L -> getString(R.string.backup_first)
            !store.backup -> if (alone.isEmpty()) getString(R.string.backup_off_none) else getString(R.string.backup_off, count(alone.size), size)
            s.running -> getString(R.string.backup_running, count(s.done), count(s.total), ui.size(maxOf(0, s.left)))
            alone.isEmpty() -> getString(R.string.backup_done)
            s.problem != "" -> getString(R.string.backup_problem, s.problem, count(alone.size), size)
            else -> getString(R.string.backup_waiting, count(alone.size), size)
        } + if (s.skipped > 0) "\n" + getString(R.string.backup_skipped, count(s.skipped)) else ""
    }

    /** False if something is still needed first. */
    private fun turnBackup(on: Boolean): Boolean {
        if (on && store.synced == 0L) { ui.toast(getString(R.string.backup_first)); return false }
        if (on && !mayChangeFiles()) return false
        gallery.backup.turn(on)
        showStatus()
        val power = getSystemService(android.os.PowerManager::class.java)
        if (on && !power.isIgnoringBatteryOptimizations(packageName)) ui.dialog(getString(R.string.battery_title), getString(R.string.battery_text), getString(R.string.go_on)) {
                @android.annotation.SuppressLint("BatteryLife")
                val ask = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName"))
                startActivity(ask)
            }
        return true
    }

    private fun showStatus() {
        statusText?.text = listOfNotNull(describe(gallery.status), getString(R.string.waiting, "%,d".format(gallery.waiting)).takeIf { gallery.waiting > 0 }).joinToString("\n")
        backupText?.text = describeBackup()
        missingButton?.visibility = if (gallery.missing.all.isNotEmpty() && store.synced != 0L) View.VISIBLE else View.GONE
    }

    private fun statusChanged() {
        showStatus()
        showNotice()
    }

    // ------------------------------------------------------------ settings

    private fun openSettings() {
        settingsFrom = if (page == Page.ALBUMS) Page.ALBUMS else Page.PHOTOS
        go(Page.SETTINGS)
    }

    private fun settingsPage(): View {
        val address = ui.input("", store.endpoint)
        val bucket = ui.input("", store.bucket)
        val access = ui.input("", store.access)
        val saved = store.access != "" && store.secret != ""
        val secret = ui.input(if (saved) getString(R.string.secret_kept) else "", secret = true)
        val status = ui.text(describe(gallery.status), 14f, ui.muted).also { statusText = it }
        val sizes = ui.row()
        fun drawSizes() {
            sizes.removeAllViews()
            for (gb in listOf(1, 2, 5, 10)) sizes.addView(ui.choice("$gb GB", gb == store.cacheGb) {
                store.cacheGb = gb
                drawSizes()
                worker.execute { originals.trim() }
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (gb > 1) marginStart = ui.dp(8) })
        }
        drawSizes()
        val kept = ui.text("", 14f, ui.muted)
        worker.execute { val size = ui.size(originals.size()); main.post { kept.text = getString(R.string.cache_hint, size) } }
        fun title(name: Int) = ui.text(getString(name), 16f, ui.ink, bold = true)
        val backup = ui.card().apply {
            addView(Switch(this@MainActivity).apply {
                text = getString(R.string.backup_title)
                setTextColor(ui.ink)
                textSize = 16f
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                isChecked = store.backup
                setOnCheckedChangeListener { _, on -> if (on != store.backup && !turnBackup(on)) isChecked = store.backup }
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(ui.text("", 14f, ui.muted).also { backupText = it }, ui.spaced(4))
            addView(ui.button(getString(R.string.missing_show)) { go(Page.MISSING) }.also { missingButton = it }, ui.spaced(12))
        }
        val library = ui.card().apply {
            addView(title(R.string.sync_title))
            addView(status, ui.spaced(4))
            addView(ui.button(getString(R.string.sync_now)) { gallery.sync() }, ui.spaced(12))
        }
        val opened = ui.card().apply {
            addView(title(R.string.cache_title))
            addView(kept, ui.spaced(4))
            addView(sizes, ui.spaced(12))
        }
        val connection = ui.card().apply {
            addView(title(R.string.bucket_title))
            addView(ui.text(getString(R.string.bucket_hint), 14f, ui.muted), ui.spaced(4))
            for ((name, input) in listOf(R.string.endpoint to address, R.string.bucket to bucket, R.string.access_key to access, R.string.secret_key to secret))
                addView(ui.field(getString(name), input), ui.spaced(14))
            fun read(e: android.widget.EditText) = e.text.toString().trim()
            fun complete() = (listOf(address, bucket, access).none { read(it) == "" } && (read(secret) != "" || saved)).also { if (!it) ui.toast(getString(R.string.fill_all)) }
            val result = ui.text("", 14f, ui.ink).apply { visibility = View.GONE }
            addView(ui.button(getString(R.string.test)) {
                if (!complete()) return@button
                hideKeyboard()
                result.visibility = View.VISIBLE
                result.text = getString(R.string.testing)
                gallery.test(S3(read(address), read(bucket), read(access), read(secret).ifEmpty { store.secret })) {
                    result.text = it
                    result.post { result.requestRectangleOnScreen(android.graphics.Rect(0, 0, result.width, result.height + ui.dp(16))) }
                }
            }, ui.spaced(18))
            addView(result, ui.spaced(8))
            addView(ui.button(getString(R.string.save_connect), primary = true) {
                if (!complete()) return@button
                val other = read(address) != store.endpoint || read(bucket) != store.bucket
                store.connect(read(address), read(bucket), read(access), read(secret).ifEmpty { null })
                if (other) gallery.reconnected()
                hideKeyboard()
                gallery.sync()
                go(Page.PHOTOS)
            }, ui.spaced(8))
        }
        val content = ui.column().apply {
            setPadding(ui.dp(14), ui.dp(4), ui.dp(14), ui.dp(24))
            listOf(backup, library, opened, connection, oldVersions()).forEachIndexed { i, card -> addView(card, ui.spaced(if (i == 0) 0 else 12)) }
        }
        showStatus()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.surface)
            addView(header(getString(R.string.settings)) { go(settingsFrom) })
            addView(ScrollView(this@MainActivity).apply { addView(content) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
    }

    /** Says how long the bucket keeps deleted files, and offers a limit if there is none. Empty until the bucket has answered. */
    private fun oldVersions(): View = ui.card().apply {
        visibility = View.GONE
        fun draw(result: Result<String?>, asked: Boolean) {
            removeAllViews()
            val rules = result.getOrElse {
                if (!asked) return
                null
            }
            val days = S3.oldVersionDays(rules)
            visibility = View.VISIBLE
            addView(ui.text(getString(R.string.versions_title), 16f, ui.ink, bold = true))
            addView(ui.text(when {
                result.isFailure -> getString(R.string.versions_failed, gallery.explain(result.exceptionOrNull()!!))
                days != null -> getString(R.string.versions_days, days)
                rules != null -> getString(R.string.versions_other)
                else -> getString(R.string.versions_kept)
            }, 14f, ui.muted), ui.spaced(4))
            if (days == null && rules == null) addView(ui.button(getString(R.string.versions_erase, OLD_VERSION_DAYS)) {
                gallery.oldVersions(OLD_VERSION_DAYS) { draw(it, true) }
            }, ui.spaced(12))
        }
        gallery.oldVersions { draw(it, false) }
    }

    // ------------------------------------------------------------ selected photos

    private fun selectionChanged() {
        val n = currentGrid()?.selection?.size ?: 0
        counter.text = getString(R.string.selected, n)
        actions.visibility = if (n > 0) View.VISIBLE else View.GONE
        listOf(photosGrid, favouritesGrid).forEach { it.cover = if (n > 0) ui.dp(48) else 0 }     // elsewhere the bar only hides the title
        normalActions.forEach { it.visibility = if (page == Page.TRASH) View.GONE else View.VISIBLE }
        trashActions.forEach { it.visibility = if (page == Page.TRASH) View.VISIBLE else View.GONE }
        updateBack()
    }

    private fun selected() = currentGrid()?.selection?.values?.toList() ?: emptyList()

    // ------------------------------------------------------------ deleting and moving

    private var news: Pair<String, (() -> Unit)?>? = null
    private val hush = Runnable { say(null) }

    /** A short message that goes away, perhaps with a way back. */
    private fun say(text: String?, undo: (() -> Unit)? = null) {
        main.removeCallbacks(hush)
        news = text?.let { it to undo }
        showNotice()
        if (text != null) main.postDelayed(hush, if (undo == null) 3000 else 7000)
    }

    private fun count(n: Int) = "%,d".format(n)

    /** True if nothing stands in the way. Files that are only in the bucket need no permission. */
    private fun allowed(some: List<Photo>) = some.none { p -> p.copies.any { it.local != null } } || mayChangeFiles()

    private fun mayChangeFiles(): Boolean {
        if (gallery.files.allowed()) return true
        ui.dialog(getString(R.string.files_title), getString(R.string.files_text), getString(R.string.open_settings)) {
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, android.net.Uri.parse("package:$packageName")))
        }
        return false
    }

    /** Inside an album only what is in that album, elsewhere every copy. */
    private fun paths(some: List<Photo>) = some.flatMap { p -> p.copies.filter { page != Page.ALBUM || it.album == album }.map { it.path } }

    private fun trash(some: List<Photo>) {
        if (some.isEmpty() || !allowed(some)) return
        val paths = paths(some)
        fun go() {
            currentGrid()?.deselect()
            gallery.change({ trash(paths) }) { ops ->
                if (ops.isNotEmpty()) say(getString(R.string.trashed, count(some.size))) { gallery.change({ restore(ops.map { it.to!! }) }) }
            }
        }
        val shared = if (page == Page.ALBUM) 0 else some.count { it.copies.size > 1 }
        if (shared == 0) go() else ui.dialog(null, getString(R.string.several_albums, count(shared)), getString(R.string.delete), danger = true) { go() }
    }

    private val editing by lazy { Editing(applicationContext, gallery.files, originals) }

    private fun saveEdited(p: Photo, crop: app.fgallery.core.Crop) {
        val beside = (p.copies.find { page == Page.ALBUM && it.album == album } ?: p.first).path
        gallery.edit(p, beside, crop, editing) { result ->
            if (isDestroyed) return@edit
            result.onSuccess { (path, smaller) ->
                if (viewer.current?.key == p.key) viewer.awaited = path
                editor.close()
                say(getString(if (smaller) R.string.edited_smaller else R.string.edited))
            }.onFailure {
                editor.setSaving(false)
                ui.toast(getString(R.string.edit_failed, gallery.explain(it)))
            }
        }
    }

    private fun restore(some: List<Photo>) {
        if (!allowed(some)) return
        currentGrid()?.deselect()
        gallery.change({ restore(some.flatMap { p -> p.copies.map { it.path } }) }) { say(getString(R.string.restored, count(some.size))) }
    }

    private fun erase(some: List<Photo>) {
        if (some.isEmpty() || !allowed(some)) return
        ui.dialog(null, getString(R.string.erase_question, count(some.size)), getString(R.string.erase), danger = true) {
            currentGrid()?.deselect()
            gallery.change({ erase(some.flatMap { p -> p.copies.map { it.path } }) })
        }
    }

    private fun trashPage(): View {
        (albumGrid.parent as? android.view.ViewGroup)?.removeView(albumGrid)
        albumGrid.show(emptyList())
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.surface)
            addView(header(getString(R.string.trash)) { go(Page.ALBUMS) }.apply {
                addView(ui.flat(getString(R.string.empty_trash), ui.danger) { erase(gallery.trashed) }.also { emptyButton = it })
            })
            addView(ui.text(getString(R.string.trash_hint), 14f, ui.muted).apply { setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(4)); trashText = this })
            addView(albumGrid, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            showTrash()
        }
    }

    private var trashText: android.widget.TextView? = null
    private var emptyButton: View? = null
    private fun showTrash() {
        albumGrid.show(gallery.trashed)
        for (v in listOf(trashText, emptyButton)) v?.visibility = if (gallery.trashed.isEmpty()) View.GONE else View.VISIBLE
    }

    // Choosing an album for the selected photos.
    private var picked: List<String> = emptyList()
    private var pickedFrom = Page.PHOTOS
    private var keep = false
    private var picker: Albums? = null

    private fun pickAlbum() {
        val some = selected()
        if (!allowed(some)) return
        // Outside an album, a photo that is in several is moved from the first.
        picked = some.map { p -> (p.copies.find { page == Page.ALBUM && it.album == album } ?: p.first).path }
        pickedFrom = page
        keep = false
        go(Page.PICK)
    }

    private fun endPicking() {
        picked = emptyList()
        if (pickedFrom == Page.ALBUM && albumList.none { it.path == album }) pickedFrom = Page.ALBUMS
        go(pickedFrom)
        if (pickedFrom == Page.ALBUM) albumList.find { it.path == album }?.let { albumGrid.show(it.photos) }
    }

    private fun pickPage(): View {
        val modes = ui.row().apply { setPadding(ui.dp(14), ui.dp(4), ui.dp(14), ui.dp(2)) }
        val head = header("") { endPicking() }
        fun drawModes() {
            modes.removeAllViews()
            for (k in listOf(false, true)) modes.addView(ui.choice(getString(if (k) R.string.copy else R.string.move), k == keep) { keep = k; drawModes() },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { if (k) marginStart = ui.dp(8) })
            (head.getChildAt(1) as android.widget.TextView).text = getString(R.string.choose_album, resources.getString(if (keep) R.string.copy else R.string.move) + " " + count(picked.size))
        }
        drawModes()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ui.surface)
            addView(head)
            addView(modes)
            addView(Albums(this@MainActivity, ui, gallery.thumbs, listOf(ui.iconButton(R.drawable.add, R.string.new_album, ui.accent) { newAlbum() })) { put(it.path) }.apply { show(albumList); picker = this },
                LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
    }

    private fun newAlbum() {
        val name = ui.input(getString(R.string.album_name))
        val content = FrameLayout(this).apply { setPadding(ui.dp(20), ui.dp(12), ui.dp(20), 0); addView(name) }
        ui.dialog(getString(R.string.new_album), null, getString(R.string.create), content = content) {
            val text = name.text.toString().trim()
            if (text == "" || text.startsWith(".") || text.length > 80 || text.any { it in "/\\:*?\"<>|" || it < ' ' }) ui.toast(getString(R.string.bad_name))
            else put("Pictures/$text")
        }
        name.requestFocus()
    }

    private fun put(target: String) {
        val some = picked
        val k = keep
        endPicking()
        gallery.change({ put(some, target, k) }) { ops ->
            say(getString(if (k) R.string.copied else R.string.moved, count(ops.size), target.substringAfterLast('/').ifEmpty { getString(R.string.top_folder) }))
        }
    }

    private fun favouriteSelected() {
        val grid = currentGrid() ?: return
        val some = grid.selection.values.toList()
        grid.deselect()
        gallery.setFavourite(some, some.any { it !in store.favourites })
    }

    private fun share(some: List<Photo>) {
        val waiting = some.any { it.local == null && originals.cached(it) == null }
        worker.execute {
            val result = runCatching {
                some.mapIndexed { i, p ->
                    if (waiting) main.post { if (!isDestroyed) { notice.removeAllViews(); notice.addView(ui.notice(getString(R.string.preparing, i + 1, some.size))); notice.visibility = View.VISIBLE } }
                    originals.shareable(p)
                }
            }
            main.post {
                if (isDestroyed) return@post
                showNotice()
                result.onSuccess { uris ->
                    val type = if (some.all { it.video }) "video/*" else if (some.none { it.video }) "image/*" else "*/*"
                    val intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
                    else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                    intent.type = type
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    intent.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
                    startActivity(Intent.createChooser(intent, null))
                    currentGrid()?.deselect()
                }.onFailure {
                    Log.w("fgallery", "share", it)
                    ui.toast(getString(R.string.share_failed, gallery.explain(it)))
                }
            }
        }
    }

    // ------------------------------------------------------------ system

    private fun back(): Boolean {
        when {
            editor.open -> editor.leave()
            viewer.open -> viewer.close()
            currentGrid()?.selection?.isNotEmpty() == true -> currentGrid()!!.deselect()
            page == Page.MISSING -> go(Page.SETTINGS)
            page == Page.PICK -> endPicking()
            page == Page.SETTINGS -> go(settingsFrom)
            page == Page.ALBUM || page == Page.TRASH -> go(Page.ALBUMS)
            page != Page.PHOTOS -> go(Page.PHOTOS)
            else -> return false
        }
        return true
    }

    /** From Android 13 on, the system must be told in advance whether the app handles "back". */
    private fun updateBack() {
        if (Build.VERSION.SDK_INT < 33) return
        val needed = viewer.open || page != Page.PHOTOS || photosGrid.selection.isNotEmpty()
        if (needed == (backCallback != null)) return
        if (needed) backCallback = OnBackInvokedCallback { back() }.also { onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, it) }
        else {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(backCallback!!)
            backCallback = null
        }
    }

    @Deprecated("Used before Android 13")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (!back()) super.onBackPressed()
    }

    private fun darkBars() = window.insetsController?.setSystemBarsAppearance(0, APPEARANCE_LIGHT_STATUS_BARS)
    private fun lightBars() {
        val night = resources.configuration.isNightModeActive
        window.insetsController?.setSystemBarsAppearance(if (night) 0 else APPEARANCE_LIGHT_STATUS_BARS, APPEARANCE_LIGHT_STATUS_BARS)
    }

    private fun hideKeyboard() {
        val focus = currentFocus ?: return
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(focus.windowToken, 0)
        focus.clearFocus()
    }

    private fun askPermission() = requestPermissions(
        if (Build.VERSION.SDK_INT >= 33) arrayOf("android.permission.READ_MEDIA_IMAGES", "android.permission.READ_MEDIA_VIDEO")
        else arrayOf("android.permission.READ_EXTERNAL_STORAGE"), 1)

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, results: IntArray) {
        gallery.refresh()
        showNotice()
    }

    private companion object {
        const val OLD_VERSION_DAYS = 14
        const val BAR = 60      // height of the tabs in dp
        const val STRIP = 30    // and of the progress above them
    }
}
