package com.cleantv.app

import android.animation.ValueAnimator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import org.videolan.libvlc.util.VLCVideoLayout
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Live TV as a TV guide: categories on the left; on the right the programme you're on and the
 * preview, above a grid of channels against time.
 *  ▲ ▼           -> channels; ◀ ▶ -> earlier and later programmes; Back -> back to now
 *  OK            -> preview that channel; OK again -> full screen
 *  Hold OK       -> pick the channel up; ▲ ▼ move it, OK drops it, Back cancels
 *  ☰ Menu        -> channel options (favourite, move, full screen) or Settings
 *  ◀ from what's on now -> categories; ◀ again -> back to the menu
 */
class LiveActivity : AppCompatActivity(), LiveEngine.Listener {

    companion object {
        const val FAV = "__fav"
        const val ALL = "__all"
        const val EXTRA_SEARCH = "search"
    }

    private lateinit var prefs: Prefs
    private lateinit var api: XtreamApi
    private lateinit var catList: RecyclerView
    private lateinit var grid: RecyclerView
    private lateinit var infoLogoBox: View
    private lateinit var infoLogo: android.widget.ImageView
    private lateinit var infoTitle: TextView
    private lateinit var infoMeta: TextView
    private lateinit var infoProgress: ProgressBar
    private lateinit var infoDesc: TextView
    private lateinit var infoHint: TextView
    private lateinit var day: TextView
    private lateinit var times: TimeHeaderView
    private val guide = GuideState()
    private var guideAnim: ValueAnimator? = null
    private lateinit var status: TextView
    private lateinit var search: EditText
    private lateinit var firstLoad: ProgressBar
    private lateinit var catAdapter: CategoryAdapter
    private lateinit var chanAdapter: ChannelListAdapter

    // Preview
    private lateinit var previewVlc: VLCVideoLayout
    private lateinit var previewExo: PlayerView
    private lateinit var previewEmpty: TextView
    private lateinit var previewLoading: ProgressBar
    private lateinit var previewFreeze: android.widget.ImageView
    private var switching = false
    private lateinit var previewName: TextView
    private var engine: LiveEngine? = null
    private var previewKey: String? = null
    private var previewStream = -1

    // Moving a channel
    private var picked: String? = null
    private var pickedFrom: List<ChannelGroup> = emptyList()
    /** The hold that picked a channel up is still down: its release mustn't drop it. */
    private var pickHeld = false
    private var swallowCenterUp = false
    private var swallowBackUp = false

    /** The channel you were last on, to come back to with ▶. */
    private var lastChannelKey: String? = null

    private val handler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null
    private var currentCat: String = ALL
    private var catNames: Map<String, String> = emptyMap()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        api = XtreamApi(prefs.server, prefs.username, prefs.password)
        setContentView(R.layout.activity_live)

        catList = findViewById(R.id.categories)
        grid = findViewById(R.id.grid)
        infoLogoBox = findViewById(R.id.infoLogoBox)
        infoLogo = findViewById(R.id.infoLogo)
        infoTitle = findViewById(R.id.infoTitle)
        infoMeta = findViewById(R.id.infoMeta)
        infoProgress = findViewById(R.id.infoProgress)
        infoDesc = findViewById(R.id.infoDesc)
        infoHint = findViewById(R.id.infoHint)
        day = findViewById(R.id.day)
        times = findViewById(R.id.times)
        times.state = guide
        showDay(guide.window)
        status = findViewById(R.id.status)
        search = findViewById(R.id.search)
        firstLoad = findViewById(R.id.firstLoad)
        previewVlc = findViewById(R.id.previewVlc)
        previewExo = findViewById(R.id.previewExo)
        previewEmpty = findViewById(R.id.previewEmpty)
        previewLoading = findViewById(R.id.previewLoading)
        previewFreeze = findViewById(R.id.previewFreeze)
        previewName = findViewById(R.id.previewName)
        previewExo.useController = false
        previewExo.isFocusable = false

        catAdapter = CategoryAdapter { item, fromFocus ->
            if (picked != null) return@CategoryAdapter
            if (item.key == currentCat && search.text.isEmpty()) return@CategoryAdapter
            schedule(if (fromFocus) 220L else 0L) {
                search.text.clear()
                showCategory(item.key, resetScroll = true)
            }
        }
        chanAdapter = ChannelListAdapter(
            prefs,
            guide,
            onClick = { g -> onChannelPressed(g) },
            onLongClick = { g -> pickUp(g) },
            onFocus = { g -> lastChannelKey = g.key; showInfo(g) },
            onGuide = { g -> if (g.key == focusedChannel()?.key) showInfo(g) },
        )

        catList.layoutManager = CentredLayoutManager(this)
        catList.itemAnimator = null
        catList.adapter = catAdapter

        grid.layoutManager = CentredLayoutManager(this)
        grid.itemAnimator = null
        grid.adapter = chanAdapter

        // The categories step back while you're in the guide.
        val sidebar = findViewById<View>(R.id.sidebar)
        sidebar.viewTreeObserver.addOnGlobalFocusChangeListener { _, now ->
            if (now != null) sidebar.animate().alpha(if (isInside(sidebar, now)) 1f else 0.5f)
                .setDuration(220).setInterpolator(Motion.settle).start()
        }

        findViewById<View>(R.id.settings).setOnClickListener { SettingsDialog.show(this) { onSettingsChanged() } }

        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString()?.trim().orEmpty()
                if (q.isNotEmpty()) schedule(300L) { showSearch(q) }
            }
        })

        val existing = Library.data
        if (existing != null) {
            showLibrary(existing)
            refreshQuietly()
        } else load()
    }

    override fun onStart() {
        super.onStart()
        // Back from full screen: the same player carries on in the preview (no reload), on the
        // channel you were last watching, with focus on it.
        val back = EngineHandoff.take(null)
        if (back != null) {
            adoptPreview(back)
            return
        }
        val key = previewKey
        if (key != null) {
            Library.channel(key)?.let { startPreview(it) }
            focusChannel(key)
        }
    }

    private fun adoptPreview(t: EngineHandoff.Taken) {
        releasePreview()
        val e = t.engine
        engine = e
        e.listener = this
        if (e is VlcEngine) { previewExo.visibility = View.GONE; e.moveTo(previewVlc) } else { previewVlc.visibility = View.GONE; e.moveTo(previewExo) }
        e.setAspect(0)
        FrameFreeze.showUntilPlaying(previewFreeze, e)
        previewKey = t.channelKey
        previewStream = t.streamId
        chanAdapter.playingKey = t.channelKey
        previewEmpty.visibility = View.GONE
        previewLoading.visibility = if (e.isReady) View.GONE else View.VISIBLE
        Library.channel(t.channelKey)?.let { showPlaying(it.name) }
        focusChannel(t.channelKey)
    }

    override fun onStop() {
        releasePreview()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        handler.postDelayed(ticker, 60_000)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun schedule(delay: Long, block: () -> Unit) {
        pending?.let { handler.removeCallbacks(it) }
        val r = Runnable { block() }
        pending = r
        if (delay == 0L) handler.post(r) else handler.postDelayed(r, delay)
    }

    /** Every minute the "now" line moves on and finished programmes drop off. */
    private val ticker = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            if (guide.cursor in 1..now) guide.cursor = 0L
            guide.window = maxOf(guide.window, GuideModel.floorHalfHour(now))
            showDay(guide.window)
            chanAdapter.tick()
            drawGuide()
            handler.postDelayed(this, 60_000)
        }
    }

    // ------------------------------------------------------------------ loading

    /** Hidden categories may have changed: redraw from the loaded list (or reload after a refresh). */
    private fun onSettingsChanged() {
        val lib = Library.data
        if (lib != null) showLibrary(lib) else load()
    }

    private fun load() {
        // A saved list opens instantly; only the very first launch has to wait for the provider.
        val firstEver = !ChannelCache.exists
        if (firstEver) {
            firstLoad.visibility = View.VISIBLE
            status.visibility = View.VISIBLE
            status.text = "Loading your channels for the first time…"
        }
        Bg.run {
            val result = runCatching { Library.load(api) }
            Bg.ui {
                if (isFinishing || isDestroyed) return@ui
                firstLoad.visibility = View.GONE
                result.onSuccess {
                    showLibrary(it)
                    if (!firstEver) refreshQuietly()
                }.onFailure { e ->
                    status.visibility = View.VISIBLE
                    status.text = XtreamApi.friendlyError(e)
                    AlertDialog.Builder(this)
                        .setTitle("Couldn't load channels")
                        .setMessage(XtreamApi.friendlyError(e))
                        .setPositiveButton("Try again") { _, _ -> load() }
                        .setNegativeButton("Back") { _, _ -> finish() }
                        .show()
                }
            }
        }
    }

    /** Fetches a fresh list in the background and updates the screen only if something changed. */
    private fun refreshQuietly() {
        Bg.run {
            val fresh = Library.refreshInBackground(api) ?: return@run
            Bg.ui { if (!isFinishing && !isDestroyed && picked == null) applyRefresh(fresh) }
        }
    }

    private fun applyRefresh(lib: GroupedLibrary) {
        buildCategories(lib, select = currentCat)
        val q = search.text.toString().trim()
        if (q.isNotEmpty()) showSearch(q) else showCategory(currentCat, resetScroll = false)
    }

    private fun showLibrary(lib: GroupedLibrary) {
        status.visibility = View.GONE
        val favCount = lib.channels.count { prefs.favourites.contains(it.key) }
        val start = if (favCount > 0) FAV else null
        val items = buildCategories(lib, select = start)
        val first = start ?: items.getOrNull(2)?.key ?: ALL
        catAdapter.submit(items, first)
        showCategory(first, resetScroll = true)
        catList.post {
            val i = items.indexOfFirst { it.key == first }.coerceAtLeast(0)
            catList.scrollToPosition(i)
            catList.post { catList.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus() }
        }
        intent.getStringExtra(EXTRA_SEARCH)?.takeIf { it.isNotBlank() }?.let { q ->
            intent.removeExtra(EXTRA_SEARCH)
            search.setText(q)
            showSearch(q)
        }
    }

    private fun buildCategories(lib: GroupedLibrary, select: String?): List<CatItem> {
        val hidden = prefs.hiddenLiveCategories
        val visible = Library.visible(prefs)
        val counts = HashMap<String, Int>()
        for (ch in visible) for (k in ch.categoryKeys) counts[k] = (counts[k] ?: 0) + 1
        val favCount = lib.channels.count { prefs.favourites.contains(it.key) }
        val items = ArrayList<CatItem>()
        items += CatItem(FAV, "★ Favourites", favCount)
        items += CatItem(ALL, "All channels", visible.size)
        for (c in lib.categories) {
            if (c.key in hidden) continue
            val n = counts[c.key] ?: 0
            if (n > 0) items += CatItem(c.key, c.name, n)
        }
        catNames = items.associate { it.key to it.name }
        if (select != null) catAdapter.submit(items, select)
        return items
    }

    /** A category's channels, in your own order where you've arranged them. */
    private fun channelsIn(key: String): List<ChannelGroup> {
        val lib = Library.data ?: return emptyList()
        val favs = prefs.favourites
        val list = when (key) {
            FAV -> lib.channels.filter { favs.contains(it.key) }
            ALL -> Library.visible(prefs)
            else -> lib.channels.filter { key in it.categoryKeys }
        }
        return ChannelOrder.apply(list, prefs.channelOrder(key)) { it.key }
    }

    private fun showCategory(key: String, resetScroll: Boolean) {
        val changed = key != currentCat
        currentCat = key
        if (Library.data == null) return
        val list = channelsIn(key)
        if (changed) toNow(animate = false)
        showListInfo(catNames[key] ?: "", list.size)
        if (changed) {
            grid.animate().cancel()
            grid.alpha = 0f
        }
        chanAdapter.submit(list)
        if (resetScroll) grid.scrollToPosition(0)
        // The new channels fade in once they're laid out, instead of snapping into place.
        if (changed) grid.post { grid.animate().alpha(1f).setDuration(200).setInterpolator(Motion.settle).start() }
        if (list.isEmpty() && key == FAV) {
            status.visibility = View.VISIBLE
            status.text = "No favourites yet.\nPress ☰ on any channel to add it here."
        } else {
            status.visibility = View.GONE
        }
    }

    private fun showSearch(q: String) {
        if (Library.data == null) return
        val words = q.lowercase().split(' ').filter { it.isNotBlank() }
        val list = Library.visible(prefs).filter { ch -> words.all { ch.name.contains(it, ignoreCase = true) } }
        toNow(animate = false)
        showListInfo("Search “$q”", list.size)
        chanAdapter.submit(list)
        grid.scrollToPosition(0)
        status.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        status.text = "Nothing matches “$q”"
    }

    private fun focusChannel(key: String) {
        val i = chanAdapter.items.indexOfFirst { it.key == key }
        if (i < 0) return
        (grid.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(i, Motion.dp(grid, 120f))
        grid.post { grid.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus() }
    }

    // ------------------------------------------------------------------ preview and full screen

    private fun onChannelPressed(g: ChannelGroup) {
        if (picked != null) return
        if (g.key == previewKey && engine != null) fullScreen(g) else startPreview(g)
    }

    private fun startPreview(g: ChannelGroup) {
        FrameFreeze.clear(previewFreeze)
        val first = previewKey == null
        previewKey = g.key
        chanAdapter.playingKey = g.key
        if (engine == null) {
            engine = runCatching {
                if (prefs.liveEngine == LiveEngine.VLC) VlcEngine(this, previewVlc, this) else ExoEngine(this, previewExo, this)
            }.getOrElse { ExoEngine(this, previewExo, this) }
            engine?.start()
            engine?.setAspect(0)
        }
        previewEmpty.visibility = View.GONE
        previewLoading.visibility = View.VISIBLE
        val v = ChannelGrouper.playOrder(g, prefs.defaultQuality).firstOrNull() ?: g.variants.firstOrNull() ?: return
        previewStream = v.stream.id
        engine?.play(api.streamUrl(v.stream.id, prefs.useHls), prefs.useHls)
        showPlaying("${g.name}  ·  ${v.label}")
        if (first) Toast.makeText(this, "Press OK again for full screen", Toast.LENGTH_SHORT).show()
    }

    // ------------------------------------------------------------------ the guide

    /** The focused line of the guide. */
    private fun focusedRow(): ChannelListAdapter.VH? =
        window.currentFocus?.let { grid.findContainingViewHolder(it) } as? ChannelListAdapter.VH

    /** The top of the screen while you're choosing a category or searching. */
    private fun showListInfo(name: String, count: Int) {
        if (focusedRow() != null) return
        infoLogoBox.visibility = View.GONE
        infoTitle.text = name
        infoMeta.text = if (count == 1) "1 channel" else "$count channels"
        infoProgress.visibility = View.GONE
        infoDesc.text = ""
        infoHint.text = if (count > 0) "▶ for the guide" else ""
    }

    /** The programme you're on, at the top of the screen. */
    private fun showInfo(g: ChannelGroup) {
        val now = System.currentTimeMillis()
        val cells = focusedRow()?.takeIf { it.guideKey == g.key }?.timeline?.cells
        val p = cells?.let { GuideModel.at(it, guide.time) }?.programme
        showLogo(g)
        val channel = listOf(g.name, g.badges).filter { it.isNotBlank() }.joinToString("  ·  ")
        val airing = p != null && p.start <= now && p.end > now
        if (p == null) {
            infoTitle.text = g.name
            infoMeta.text = g.badges
            infoDesc.text = if (cells == null) "" else "No guide information"
        } else {
            infoTitle.text = p.title.ifBlank { g.name }
            val length = "${(p.end - p.start) / 60_000} min"
            val left = if (airing) "  ·  ${(p.end - now) / 60_000 + 1} min left" else ""
            infoMeta.text = "${Epg.time(p.start)} – ${Epg.time(p.end)}  ·  $length$left\n$channel"
            infoDesc.text = p.description ?: ""
        }
        infoProgress.visibility = if (airing) View.VISIBLE else View.GONE
        if (airing) infoProgress.progress = Epg.progress(p!!, now)
        infoHint.text = if (p != null && !airing) "Starts at ${Epg.time(p.start)}   ·   OK: watch this channel now   ·   Back: what's on now"
        else "OK: watch   ·   Hold OK: move channel   ·   ☰: options"
    }

    private var logoOf: String? = null

    private fun showLogo(g: ChannelGroup) {
        infoLogoBox.visibility = if (g.icon == null) View.GONE else View.VISIBLE
        if (g.icon == null || logoOf == g.icon) return
        logoOf = g.icon
        infoLogo.load(g.icon) {
            error(R.drawable.ic_tv)
        }
    }

    /** Redraws the times and every row for the part of the day being shown. */
    private fun drawGuide() {
        times.invalidate()
        for (i in 0 until grid.childCount) grid.getChildAt(i).findViewById<View>(R.id.timeline)?.invalidate()
    }

    private fun showDay(at: Long) {
        fun text(t: Long, pattern: String) = SimpleDateFormat(pattern, Locale.UK).format(Date(t))
        val now = System.currentTimeMillis()
        day.text = when (text(at, "yyyyMMdd")) {
            text(now, "yyyyMMdd") -> "Today"
            text(now + 24 * 3_600_000L, "yyyyMMdd") -> "Tomorrow"
            else -> text(at, "EEE d MMM")
        } + "   ${Epg.time(now)}"
    }

    private fun slideGuide(to: Long, animate: Boolean = true) {
        guideAnim?.cancel()
        showDay(to)
        val from = guide.window
        if (from == to || !animate) {
            guide.window = to
            drawGuide()
            return
        }
        guideAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260
            interpolator = Motion.settle
            addUpdateListener {
                guide.window = from + ((to - from) * (it.animatedValue as Float)).toLong()
                drawGuide()
            }
            start()
        }
        guideTarget = to
    }

    /** Where the grid is sliding to, so quick presses add up properly. */
    private var guideTarget = 0L

    private fun goTo(cell: GuideCell) {
        val now = System.currentTimeMillis()
        guide.cursor = if (cell.start <= now) 0L else cell.start
        val window = if (guideAnim?.isRunning == true) guideTarget else guide.window
        focusedRow()?.timeline?.light()
        slideGuide(GuideModel.windowFor(cell.start, window, guide.span, now))
        focusedChannel()?.let { showInfo(it) }
    }

    private fun toNow(animate: Boolean = true) {
        guide.cursor = 0L
        slideGuide(GuideModel.floorHalfHour(System.currentTimeMillis()), animate)
        focusedChannel()?.let { showInfo(it) }
    }

    private fun laterProgramme() {
        val cells = focusedRow()?.timeline?.cells ?: return
        GuideModel.after(cells, guide.time)?.let { goTo(it) }
    }

    /** False when you're already on what's showing now. */
    private fun earlierProgramme(): Boolean {
        if (guide.cursor == 0L) return false
        val cells = focusedRow()?.timeline?.cells
        val cell = cells?.let { GuideModel.before(it, guide.time, System.currentTimeMillis()) }
        if (cell != null) goTo(cell) else toNow()
        return true
    }

    private fun showPlaying(what: String) {
        previewName.text = what
        previewName.visibility = View.VISIBLE
    }

    private fun fullScreen(g: ChannelGroup) {
        if (switching) return
        val e = engine
        val open = {
            switching = false
            startActivity(
                android.content.Intent(this, PlayerActivity::class.java)
                    .putExtra(PlayerActivity.EXTRA_KEY, g.key)
                    .putStringArrayListExtra(PlayerActivity.EXTRA_LIST, ArrayList(chanAdapter.items.map { it.key }))
                    .putExtra(PlayerActivity.EXTRA_FROM_LIVE, true)
            )
            // No slide or fade between the screens: the picture just grows.
            overridePendingTransition(0, 0)
        }
        if (e != null && previewKey == g.key) {
            // The preview's player itself goes full screen: the channel keeps playing, no reload.
            // Its last picture is copied first, so full screen shows it while the player moves.
            switching = true
            FrameFreeze.capture(findViewById(R.id.previewBox)) {
                if (isFinishing || isDestroyed || engine !== e) { switching = false; return@capture }
                EngineHandoff.give(e, g.key, previewStream, prefs.useHls)
                engine = null
                open()
            }
        } else {
            releasePreview()
            open()
        }
    }

    private fun releasePreview() {
        engine?.release()
        engine = null
    }

    override fun onReady() {
        previewLoading.visibility = View.GONE
    }

    override fun onBuffering() {
        previewLoading.visibility = View.VISIBLE
    }

    override fun onError(behindLive: Boolean) {
        previewLoading.visibility = View.GONE
        previewEmpty.text = "Couldn't preview this channel.\nPress OK again to try every version in full screen."
        previewEmpty.visibility = View.VISIBLE
    }

    override fun onEnded() {
        previewKey?.let { k -> Library.channel(k)?.let { startPreview(it) } }
    }

    override fun onTracksChanged() {}

    // ------------------------------------------------------------------ moving channels

    private fun pickUp(g: ChannelGroup) {
        if (search.text.isNotBlank()) {
            Toast.makeText(this, "Clear the search to move channels", Toast.LENGTH_SHORT).show()
            return
        }
        picked = g.key
        pickedFrom = chanAdapter.items
        pickHeld = true
        chanAdapter.pickedKey = g.key
    }

    private fun moveBy(delta: Int) {
        val key = picked ?: return
        val from = chanAdapter.items.indexOfFirst { it.key == key }
        val to = from + delta
        if (from < 0 || to !in chanAdapter.items.indices) return
        chanAdapter.move(from, to)
        grid.scrollToPosition(to)
        grid.post { grid.findViewHolderForAdapterPosition(to)?.itemView?.requestFocus() }
    }

    private fun drop() {
        val key = picked ?: return
        prefs.setChannelOrder(currentCat, chanAdapter.items.map { it.key })
        picked = null
        chanAdapter.pickedKey = null
        Toast.makeText(this, "Order saved for ${catNames[currentCat] ?: "this category"}", Toast.LENGTH_SHORT).show()
        focusChannel(key)
    }

    private fun cancelMove() {
        val key = picked ?: return
        picked = null
        chanAdapter.pickedKey = null
        chanAdapter.submit(pickedFrom)
        focusChannel(key)
    }

    // ------------------------------------------------------------------ menus and keys

    private fun focusedChannel(): ChannelGroup? =
        focusedRow()?.let { chanAdapter.items.getOrNull(it.bindingAdapterPosition) }

    private fun channelMenu(g: ChannelGroup) {
        val fav = prefs.favourites.contains(g.key)
        val options = arrayOf(
            if (fav) "Remove from favourites" else "Add to favourites",
            "Move this channel",
            "Watch full screen",
            "Settings",
        )
        AlertDialog.Builder(this)
            .setTitle(g.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> toggleFavourite(g)
                    1 -> { pickUp(g); pickHeld = false }
                    2 -> fullScreen(g)
                    3 -> SettingsDialog.show(this) { onSettingsChanged() }
                }
            }
            .show()
    }

    private fun toggleFavourite(g: ChannelGroup) {
        val favs = prefs.favourites.toMutableSet()
        val added = favs.add(g.key)
        if (!added) favs.remove(g.key)
        prefs.favourites = favs
        Toast.makeText(this, if (added) "Added ${g.name} to favourites" else "Removed ${g.name} from favourites", Toast.LENGTH_SHORT).show()
        catAdapter.updateCount(FAV, favs.size)
        if (currentCat == FAV && search.text.isEmpty()) showCategory(FAV, resetScroll = false) else chanAdapter.refresh(g.key)
    }

    private fun isCenter(code: Int) =
        code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val down = event.action == KeyEvent.ACTION_DOWN

        // Moving a channel: ▲ ▼ move it, OK drops it, Back cancels; nothing else.
        if (picked != null) {
            when {
                isCenter(code) -> {
                    if (pickHeld) {
                        // Still the hold that picked it up: let the release through (it doesn't click).
                        if (!down) { pickHeld = false; return super.dispatchKeyEvent(event) }
                        return true
                    }
                    if (down && event.repeatCount == 0) { drop(); swallowCenterUp = true }
                    return true
                }
                code == KeyEvent.KEYCODE_DPAD_UP -> { if (down) moveBy(-1); return true }
                code == KeyEvent.KEYCODE_DPAD_DOWN -> { if (down) moveBy(1); return true }
                code == KeyEvent.KEYCODE_BACK -> { if (down) cancelMove(); return true }
                code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_MENU -> return true
            }
        }
        if (swallowCenterUp && isCenter(code) && !down) {
            swallowCenterUp = false
            return true
        }
        if (swallowBackUp && code == KeyEvent.KEYCODE_BACK && !down) {
            swallowBackUp = false
            return true
        }
        if (down) {
            val focus = window.currentFocus
            when (code) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (focus != null && isInside(catList, focus) && chanAdapter.itemCount > 0) {
                    toNow(animate = false)
                    // ▶ from the categories goes back to the channel you were on.
                    val key = lastChannelKey?.takeIf { k -> chanAdapter.items.any { it.key == k } }
                    if (key != null) focusChannel(key) else grid.post {
                        val first = (grid.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition().coerceAtLeast(0)
                        grid.findViewHolderForAdapterPosition(first)?.itemView?.requestFocus()
                    }
                    return true
                } else if (focus != null && isInside(grid, focus)) {
                    laterProgramme()
                    return true
                }
                // The first and last channels are the ends of the grid: don't wander off into the categories.
                KeyEvent.KEYCODE_DPAD_UP -> if (focusedRow()?.bindingAdapterPosition == 0) return true
                KeyEvent.KEYCODE_DPAD_DOWN -> if (focusedRow()?.bindingAdapterPosition == chanAdapter.itemCount - 1) return true
                KeyEvent.KEYCODE_BACK -> if (guide.cursor != 0L && focusedRow() != null) {
                    toNow()
                    swallowBackUp = true
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    val g = focusedChannel()
                    if (g != null) channelMenu(g) else SettingsDialog.show(this) { onSettingsChanged() }
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> if (focus != null && isInside(grid, focus)) {
                    // ◀ goes back a programme; from what's on now, to the category you're in.
                    // A held ◀ stops at now rather than running on into the menu.
                    if (!earlierProgramme() && event.repeatCount == 0) focusCurrentCategory()
                    return true
                } else if (focus != null && (isInside(catList, focus) || focus === search ||
                        focus.id == R.id.settings)) {
                    // ◀ from the categories goes back to the menu, on Live TV.
                    MainActivity.openRailOn = "live"
                    finish()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** Focus the category you're in (or the search box while searching), scrolling to it if needed. */
    private fun focusCurrentCategory() {
        if (search.text.isNotBlank()) {
            search.requestFocus(); return
        }
        val i = catAdapter.items.indexOfFirst { it.key == currentCat }
        if (i < 0) {
            catList.requestFocus(); return
        }
        val holder = catList.findViewHolderForAdapterPosition(i)
        if (holder != null) holder.itemView.requestFocus()
        else {
            (catList.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(i, Motion.dp(catList, 120f))
            catList.post { catList.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus() }
        }
    }

    private fun isInside(parent: View, v: View): Boolean {
        var p: View? = v
        while (p != null) {
            if (p === parent) return true
            p = p.parent as? View
        }
        return false
    }
}
