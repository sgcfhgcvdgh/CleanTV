package com.cleantv.app

import android.animation.ValueAnimator
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import coil.load
import java.util.concurrent.atomic.AtomicInteger

/**
 * Home, Movies, TV Shows and My List: a billboard for the title in focus over rows of cards,
 * with the menu rail on the left.
 */
class MainActivity : AppCompatActivity(), CardHost {

    companion object {
        /** Set by Sports and Live TV when ◀ at their left edge should land on this menu item. */
        var openRailOn: String? = null
    }

    private enum class Section { HOME, MOVIES, SHOWS, MYLIST }

    private data class Featured(val title: Title, val kicker: String, val match: Int)

    private class NavItem(val id: String, val label: String, val icon: Int) {
        lateinit var view: View
    }

    private lateinit var prefs: Prefs
    private lateinit var root: View
    private lateinit var backdrops: Array<ImageView>
    private var front = 0
    private lateinit var heroKicker: TextView
    private lateinit var heroTitle: TextView
    private lateinit var heroMatch: TextView
    private lateinit var heroMeta: TextView
    private lateinit var heroScores: LinearLayout
    private lateinit var heroPlot: TextView
    private lateinit var heroButtons: View
    private lateinit var heroPlay: View
    private lateinit var heroPlayText: TextView
    private lateinit var rowsView: RecyclerView
    private lateinit var rowsAdapter: RowsAdapter
    private lateinit var status: TextView
    private lateinit var rail: LinearLayout
    private lateinit var railDim: View
    private lateinit var intro: View

    private val handler = Handler(Looper.getMainLooper())
    private var section = Section.HOME
    private var featured: Featured? = null
    private var heroShowing: String? = null
    private var currentBackdrop: String? = null
    private var railOpen = false
    /** The menu only takes focus when you ask for it (◀ at the left edge, or Back). */
    private var railAllowed = false
    private var railAnim: ValueAnimator? = null
    private var lastContentFocus: View? = null
    private var liveRow: Row? = null
    private var loading = false
    private var firstRender = true
    private val nav = listOf(
        NavItem("search", "Search", R.drawable.ic_search),
        NavItem("home", "Home", R.drawable.ic_home),
        NavItem("live", "Live TV", R.drawable.ic_live),
        NavItem("movies", "Movies", R.drawable.ic_movie),
        NavItem("shows", "TV Shows", R.drawable.ic_shows),
        NavItem("sports", "Sports", R.drawable.ic_trophy),
        NavItem("mylist", "My List", R.drawable.ic_list),
        NavItem("settings", "Settings", R.drawable.ic_tune),
    )

    // ------------------------------------------------------------------ setup

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        if (!prefs.isLoggedIn) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        setContentView(R.layout.activity_main)
        root = findViewById(R.id.root)
        backdrops = arrayOf(findViewById(R.id.backdropA), findViewById(R.id.backdropB))
        heroKicker = findViewById(R.id.heroKicker)
        heroTitle = findViewById(R.id.heroTitle)
        heroMatch = findViewById(R.id.heroMatch)
        heroMeta = findViewById(R.id.heroMeta)
        heroScores = findViewById(R.id.heroScores)
        heroPlot = findViewById(R.id.heroPlot)
        heroButtons = findViewById(R.id.heroButtons)
        heroPlay = findViewById(R.id.heroPlay)
        heroPlayText = findViewById(R.id.heroPlayText)
        rowsView = findViewById(R.id.rows)
        status = findViewById(R.id.status)
        rail = findViewById(R.id.rail)
        railDim = findViewById(R.id.railDim)
        intro = findViewById(R.id.intro)

        rowsAdapter = RowsAdapter(this)
        rowsView.layoutManager = KeylineLayoutManager(this, RecyclerView.VERTICAL)
        rowsView.adapter = rowsAdapter
        rowsView.itemAnimator = null
        rowsView.setItemViewCacheSize(6)

        heroPlay.setOnClickListener { featured?.let { play(it.title) } }
        findViewById<View>(R.id.heroInfo).setOnClickListener { featured?.let { Playback.openDetails(this, it.title) } }
        listOf(heroPlay, findViewById<View>(R.id.heroInfo)).forEach { b ->
            b.setOnFocusChangeListener { v, has -> Motion.focus(v, has, 1.06f) }
        }

        buildRail()
        CrashReport.showIfAny(this)
        root.viewTreeObserver.addOnGlobalFocusChangeListener { _, now -> onFocusMoved(now) }

        val needsLoad = !Catalog.moviesLoaded && !Catalog.showsLoaded
        if (needsLoad) playIntro()
        load()
    }

    private var seenState = ""

    /** What the rows depend on besides the library: history and My List. */
    private fun rowState() = prefs.historyJson.hashCode().toString() + "|" + prefs.myList.hashCode()

    override fun onResume() {
        super.onResume()
        // Coming back from a film or episode: rebuild only if Continue Watching or My List changed.
        val state = rowState()
        if (!firstRender && !loading && state != seenState) render(keepFocus = true)
        seenState = state
        openRailOn?.let { id ->
            openRailOn = null
            nav.firstOrNull { it.id == id }?.view?.let { v ->
                railAllowed = true
                v.post { v.requestFocus() }
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ intro

    private fun playIntro() {
        intro.visibility = View.VISIBLE
        val mark = findViewById<View>(R.id.introMark)
        val bar = findViewById<View>(R.id.introBar)
        mark.alpha = 0f
        mark.scaleX = 1.35f; mark.scaleY = 1.35f
        mark.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(900).setInterpolator(Motion.settle).start()
        bar.scaleX = 0f
        bar.pivotX = 0f
        bar.animate().scaleX(1f).setStartDelay(350).setDuration(700).setInterpolator(Motion.settle).start()
        findViewById<View>(R.id.introStatus).animate().alpha(1f).setStartDelay(1400).setDuration(400).start()
        findViewById<TextView>(R.id.introStatus).text = "Loading your films and shows…"
    }

    private fun endIntro() {
        if (intro.visibility != View.VISIBLE) return
        val content = findViewById<View>(R.id.content)
        content.scaleX = 1.06f; content.scaleY = 1.06f
        content.animate().scaleX(1f).scaleY(1f).setDuration(900).setInterpolator(Motion.settle).start()
        intro.animate().alpha(0f).setStartDelay(150).setDuration(600).withEndAction { intro.visibility = View.GONE }.start()
    }

    // ------------------------------------------------------------------ rail

    private fun buildRail() {
        val inflater = LayoutInflater.from(this)
        // The Clean TV mark, plain white, at the top of the menu.
        rail.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_mark)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            val size = Motion.dp(rail, 28f)
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                bottomMargin = Motion.dp(rail, 40f)
            }
        })
        for (item in nav) {
            val v = inflater.inflate(R.layout.item_nav, rail, false)
            v.findViewById<ImageView>(R.id.navIcon).setImageResource(item.icon)
            v.findViewById<TextView>(R.id.navLabel).text = item.label
            v.contentDescription = item.label
            v.setOnClickListener { onNav(item.id) }
            item.view = v
            rail.addView(v)
        }
        markSection()
    }

    private fun markSection() {
        val id = when (section) {
            Section.HOME -> "home"; Section.MOVIES -> "movies"; Section.SHOWS -> "shows"; Section.MYLIST -> "mylist"
        }
        nav.forEach { it.view.isSelected = it.id == id }
    }

    private fun onNav(id: String) {
        when (id) {
            "search" -> startActivity(Intent(this, SearchActivity::class.java))
            "sports" -> startActivity(Intent(this, SportsActivity::class.java))
            "live" -> startActivity(Intent(this, LiveActivity::class.java))
            "settings" -> SettingsDialog.show(this) { reload() }
            "home" -> switchSection(Section.HOME)
            "movies" -> switchSection(Section.MOVIES)
            "shows" -> switchSection(Section.SHOWS)
            "mylist" -> switchSection(Section.MYLIST)
        }
    }

    private fun setRailOpen(open: Boolean) {
        if (railOpen == open) return
        railOpen = open
        val closed = resources.getDimensionPixelSize(R.dimen.rail_closed)
        val full = resources.getDimensionPixelSize(R.dimen.rail_open)
        val from = rail.clipBounds?.width() ?: if (open) closed else full
        railAnim?.cancel()
        // The menu is laid out once at full width and uncovered from the left; resizing it on
        // every frame made the whole page lay itself out again and stutter.
        setRailWidth(full)
        rail.clipBounds = Rect(0, 0, from, root.height)
        railAnim = ValueAnimator.ofInt(from, if (open) full else closed).apply {
            duration = 260
            interpolator = Motion.settle
            addUpdateListener { rail.clipBounds = Rect(0, 0, it.animatedValue as Int, root.height) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (cancelled) return
                    rail.clipBounds = null
                    if (!open) {
                        setRailWidth(closed)
                        rail.setBackgroundResource(R.drawable.bg_rail)
                    }
                }
            })
            start()
        }
        if (open) rail.setBackgroundResource(R.drawable.bg_rail_open)
        railDim.animate().alpha(if (open) 1f else 0f).setDuration(280).start()
        nav.forEachIndexed { i, item ->
            item.view.findViewById<View>(R.id.navLabel).animate()
                .alpha(if (open) 1f else 0f).setStartDelay(if (open) 40L + i * 18L else 0L)
                .setDuration(200).start()
        }
    }

    private fun setRailWidth(w: Int) {
        if (rail.layoutParams.width == w) return
        rail.layoutParams.width = w
        rail.requestLayout()
    }

    private fun isIn(parent: View, v: View?): Boolean {
        var p: View? = v
        while (p != null) {
            if (p === parent) return true
            p = p.parent as? View
        }
        return false
    }

    private fun onFocusMoved(now: View?) {
        if (now == null) return
        val inRail = isIn(rail, now)
        if (inRail && !railAllowed) {
            // Focus drifted into the menu on its own (first load, a list refresh): send it back.
            root.post { contentFocusTarget().requestFocus() }
            return
        }
        setRailOpen(inRail)
        if (inRail) return
        railAllowed = false
        lastContentFocus = now
        val inHero = isIn(heroButtons, now)
        heroButtons.animate().alpha(if (inHero) 1f else 0f).setDuration(220).start()
        if (inHero) featured?.let { showHero(it.title, it.kicker, it.match) }
        dimRows(if (inHero) null else now)
    }

    private fun contentFocusTarget(): View =
        lastContentFocus?.takeIf { it.isAttachedToWindow && it.isShown && !isIn(rail, it) }
            ?: heroPlay.takeIf { featured != null && it.isShown }
            ?: firstRowCard() ?: heroPlay

    private fun firstRowCard(): View? {
        val row = rowsView.findViewHolderForAdapterPosition(0) as? RowsAdapter.VH ?: return null
        val lm = row.list.layoutManager as? KeylineLayoutManager ?: return null
        val pos = lm.findFirstCompletelyVisibleItemPosition().takeIf { it >= 0 } ?: 0
        return row.list.findViewHolderForAdapterPosition(pos)?.itemView
    }

    /** The row you're on stays bright, the others dim slightly. */
    private fun dimRows(focus: View?) = Rows.dim(rowsView, focus, idle = 0.9f)

    // ------------------------------------------------------------------ loading

    private fun reload() {
        rowsAdapter.forgetScroll()
        load()
    }

    private fun load() {
        if (loading) return
        loading = true
        val api = XtreamApi(prefs.server, prefs.username, prefs.password)
        val remaining = AtomicInteger(2)
        var movieError: Throwable? = null
        var showError: Throwable? = null
        fun done() {
            if (remaining.decrementAndGet() > 0) {
                // The first half (films or series) is in: show Home now, the rest slots in after.
                Bg.ui {
                    if (!isFinishing && firstRender && (Catalog.movies.isNotEmpty() || Catalog.shows.isNotEmpty())) {
                        status.visibility = View.GONE
                        render(keepFocus = false)
                    }
                }
                return
            }
            Bg.ui {
                loading = false
                if (isFinishing || isDestroyed) return@ui
                if (Catalog.movies.isEmpty() && Catalog.shows.isEmpty()) {
                    val e = movieError ?: showError
                    endIntro()
                    status.visibility = View.VISIBLE
                    status.text = e?.let { XtreamApi.friendlyError(it) } ?: "Your account has no films or shows"
                    if (e != null) AlertDialog.Builder(this)
                        .setTitle("Couldn't load your library")
                        .setMessage(XtreamApi.friendlyError(e))
                        .setPositiveButton("Try again") { _, _ -> load() }
                        .setNeutralButton("Live TV") { _, _ -> startActivity(Intent(this, LiveActivity::class.java)) }
                        .setNegativeButton("Change login") { _, _ ->
                            startActivity(Intent(this, LoginActivity::class.java).putExtra(LoginActivity.EXTRA_RELOGIN, true))
                            finish()
                        }
                        .show()
                    return@ui
                }
                status.visibility = View.GONE
                render(keepFocus = !firstRender)
                loadLiveSports()
                loadCriticPicks()
                // Channels are big: fetch them once Home has settled, so browsing stays smooth.
                handler.postDelayed({ if (!isFinishing) loadChannelsQuietly() }, 6_000)
            }
        }
        Bg.run {
            // The lists saved on this TV open Home almost at once; fresh ones follow quietly later.
            if (!Catalog.moviesLoaded || !Catalog.showsLoaded) runCatching { Catalog.openSaved(api) }
            if (Catalog.moviesLoaded && Catalog.showsLoaded) {
                remaining.set(1)
                done()
                handler.postDelayed({ refreshLibraryQuietly() }, 15_000)
                return@run
            }
            Bg.run {
                if (!Catalog.moviesLoaded) runCatching { Catalog.loadMovies(api) }.onFailure { movieError = it }
                done()
            }
            Bg.run {
                if (!Catalog.showsLoaded) runCatching { Catalog.loadShows(api) }.onFailure { showError = it }
                done()
            }
        }
    }

    /** Fetches new films and shows behind the scenes once the saved lists are half a day old. */
    private fun refreshLibraryQuietly() {
        if (isFinishing || isDestroyed) return
        val api = XtreamApi(prefs.server, prefs.username, prefs.password)
        kotlin.concurrent.thread(name = "library-refresh") {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val changed = runCatching { Catalog.refreshIfOld(api) }.getOrDefault(false)
            if (changed) Bg.ui {
                if (isFinishing || isDestroyed) return@ui
                render(keepFocus = true)
                loadCriticPicks()
            }
        }
    }

    /** Matches the critics' must-watch list to your library, then adds those rows. */
    private fun loadCriticPicks() {
        Bg.run {
            val before = CriticPicks.version
            runCatching { CriticPicks.load(applicationContext) }
            if (CriticPicks.version != before) Bg.ui { if (!isFinishing && !isDestroyed) render(keepFocus = true) }
        }
    }

    /** Channels load in the background for the Favourites row and for matching live games. */
    private fun loadChannelsQuietly() {
        if (Library.data != null) return
        Bg.run {
            val api = XtreamApi(prefs.server, prefs.username, prefs.password)
            runCatching { Library.load(api) }
            // Opened from the saved list: fetch a fresh one quietly for the rest of the app to use.
            Library.refreshInBackground(api)
            Bg.ui {
                if (isFinishing) return@ui
                if (prefs.favourites.isNotEmpty() && section == Section.HOME) render(keepFocus = true)
                loadLiveSports()
            }
        }
    }

    private fun loadLiveSports() {
        if (section != Section.HOME) return
        val leagues = SportsCatalog.all.leagues
        Bg.run {
            val all = leagues.flatMap { l -> runCatching { SportsFeed.games(l, extraDays = false) }.getOrDefault(emptyList()) }
            val games = all.filter { it.state == GameState.LIVE }
            // Matching every game now (in the background) means Sports opens with its channels ready.
            // On Home: names and TV listings only, no burst of guide requests to your provider.
            val found = if (Library.data != null) SportsGuide.matchAll(prefs, all, useGuide = false) else emptyMap()
            val cards = games.map { g -> Card.GameCard(g, SportsGuide.watchable(found[g.id])) }
                .sortedByDescending { it.watchable }
            Bg.ui {
                if (isFinishing || section != Section.HOME) return@ui
                val row = if (cards.isEmpty()) null else Row("live-sports", "Live sports now", cards, RowStyle.GAME)
                val had = liveRow != null
                liveRow = row
                when {
                    row != null && had -> rowsAdapter.update(row)
                    row != null || had -> render(keepFocus = true)
                }
            }
        }
    }

    // ------------------------------------------------------------------ rows

    private fun switchSection(s: Section) {
        if (section == s) {
            heroPlay.requestFocus(); return
        }
        section = s
        markSection()
        rowsAdapter.forgetScroll()
        Rows.forgetPositions()
        val content = findViewById<View>(R.id.content)
        sectionChanging = true
        handler.removeCallbacks(slowSection)
        content.animate().alpha(0f).setStartDelay(0).setDuration(120).withEndAction {
            // The page comes back once its rows are in place (applyRows), so nothing pops in.
            handler.postDelayed(slowSection, 400)
            render(keepFocus = false)
        }.start()
        if (s == Section.HOME) loadLiveSports()
    }

    /** True from choosing a page in the menu until its rows are on screen. */
    private var sectionChanging = false

    /** Only if a page takes a moment: say so rather than leave the screen empty. */
    private val slowSection = Runnable {
        if (!sectionChanging) return@Runnable
        status.visibility = View.VISIBLE
        status.text = when (section) { Section.MOVIES -> "Loading films…"; Section.SHOWS -> "Loading TV shows…"; else -> "Loading…" }
        findViewById<View>(R.id.content).animate().alpha(1f).setDuration(160).start()
    }

    private fun revealSection() {
        if (!sectionChanging) return
        sectionChanging = false
        handler.removeCallbacks(slowSection)
        val content = findViewById<View>(R.id.content)
        content.animate().cancel()
        content.alpha = 0f
        content.translationY = Motion.dp(this, 10f)
        // Two steps on: the rows are laid out and drawn, and the fade has the screen to itself.
        rowsView.post {
            rowsView.post {
                content.animate().alpha(1f).translationY(0f).setDuration(280).setInterpolator(Motion.settle).withLayer().start()
            }
        }
    }

    private fun render(keepFocus: Boolean) {
        val s = section
        // Ready-built rows show at once; otherwise they're built off the screen's thread.
        val cached = synchronized(rowsCache) { rowsCache[s]?.takeIf { it.first == cacheKey(s) }?.second }
        if (cached != null) {
            applyRows(s, cached, keepFocus)
            return
        }
        Bg.run {
            val built = rowsFor(s)
            Bg.ui { applyRows(s, built, keepFocus) }
        }
    }

    private fun applyRows(s: Section, built: Pair<List<Row>, Featured?>, keepFocus: Boolean) {
        val (rows, feat) = built
        run {
            run {
                if (isFinishing || isDestroyed || s != section) return
                val first = firstRender
                firstRender = false
                rowsAdapter.submit(rows)
                featured = feat
                heroButtons.visibility = if (feat != null) View.VISIBLE else View.INVISIBLE
                heroPlayText.text = feat?.let { playLabel(it.title) } ?: "Play"
                if (!keepFocus || first) {
                    rowsView.scrollToPosition(0)
                    feat?.let { showHero(it.title, it.kicker, it.match) }
                    if (feat != null) heroPlay.requestFocus()
                    // Once laid out, make sure focus is on the page, not the menu.
                    rowsView.post {
                        val f = currentFocus
                        if (f == null || isIn(rail, f)) contentFocusTarget().requestFocus()
                    }
                }
                if (rows.isEmpty()) {
                    status.visibility = View.VISIBLE
                    status.text = if (s == Section.MYLIST) "Nothing in My List yet.\nHold OK on any film or show, or use + My List on its page."
                    else "Nothing here yet"
                } else status.visibility = View.GONE
                revealSection()
                endIntro()
                upgradeBecauseRows(rows)
                if (s == Section.HOME && first) prewarm()
            }
        }
    }

    private fun newestOf(s: Section): List<Title> = when (s) {
        Section.MOVIES -> Catalog.index.newestMovies
        Section.SHOWS -> Catalog.index.newestShows
        else -> Catalog.index.newestMovies + Catalog.index.newestShows
    }

    /** Built rows per section, reused while nothing they depend on has changed. */
    private val rowsCache = HashMap<Section, Pair<String, Pair<List<Row>, Featured?>>>()

    private fun cacheKey(s: Section) = listOf(
        Catalog.index.version, rowState(), Library.data != null, liveRow?.cards?.size ?: -1, prefs.favourites.size,
        CriticPicks.version,
    ).joinToString("|")

    private fun rowsFor(s: Section): Pair<List<Row>, Featured?> {
        val key = cacheKey(s)
        synchronized(rowsCache) { rowsCache[s]?.takeIf { it.first == key }?.let { return it.second } }
        val built = buildRows(s)
        synchronized(rowsCache) { rowsCache[s] = key to built }
        return built
    }

    /** Builds Movies and TV Shows in the background, so opening them from the menu is instant. */
    private fun prewarm() {
        Bg.run {
            for (s in listOf(Section.MOVIES, Section.SHOWS)) runCatching { rowsFor(s) }
        }
    }

    private fun playLabel(t: Title): String {
        val w = History.entries(prefs).firstOrNull { it.key == t.key }
        return when {
            w == null -> "Play"
            t.kind == Kind.SHOW && w.episode != null -> "Resume ${w.episode}"
            w.inProgress -> "Resume"
            else -> "Play"
        }
    }

    private fun buildRows(s: Section): Pair<List<Row>, Featured?> {
        val history = History.entries(prefs)
        val profile = Recommender.profile(history)
        val pool = when (s) {
            Section.MOVIES -> Catalog.movies
            Section.SHOWS -> Catalog.shows
            else -> Catalog.all
        }
        val picks = Recommender.topPicks(profile, pool, 40)
        val best = picks.firstOrNull()?.second ?: 0.0
        val match = HashMap<String, Int>()
        picks.forEach { (t, sc) -> match[t.key] = Recommender.matchPercent(sc, best) }
        fun card(t: Title) = Card.TitleCard(t, match = match[t.key] ?: 0)
        val rows = ArrayList<Row>()

        // Continue watching
        val cont = history.filter { it.inProgress || (it.kind == Kind.SHOW && it.episodeIndex >= 0) }
            .filter { s == Section.HOME || s == Section.MYLIST || (s == Section.MOVIES) == (it.kind == Kind.MOVIE) }
            .mapNotNull { w ->
                val t = Catalog.title(w.key) ?: return@mapNotNull null
                Card.TitleCard(
                    t, progress = if (w.durationMs > 0) w.fraction else 0f,
                    subtitle = if (t.kind == Kind.SHOW && w.episode != null) w.episode else "Resume",
                    episodeIndex = w.episodeIndex,
                )
            }.take(20)
        if (cont.isNotEmpty()) rows += Row("continue", "Continue watching", cont, RowStyle.WIDE)

        if (s == Section.MYLIST) {
            val mine = prefs.myList.mapNotNull { Catalog.title(it) }
            if (mine.isNotEmpty()) rows += Row("mylist", "My List", mine.map { card(it) })
            mine.filter { it.kind == Kind.MOVIE }.takeIf { it.size > 1 }?.let { rows += Row("mylist-m", "Films in My List", it.map { t -> card(t) }) }
            mine.filter { it.kind == Kind.SHOW }.takeIf { it.size > 1 }?.let { rows += Row("mylist-s", "Shows in My List", it.map { t -> card(t) }) }
            val feat = mine.firstOrNull()?.let { Featured(it, "In My List", match[it.key] ?: 0) }
            return rows to feat
        }

        if (picks.isNotEmpty()) rows += Row("picks", "Top picks for you", picks.map { card(it.first) })

        // Must-watch by professional critics (Rotten Tomatoes Tomatometer / Metascore).
        fun criticRow(kind: Kind, id: String, label: String) {
            val list = CriticPicks.picks(kind)
            if (list.size >= 4) rows += Row(id, label, list.map { (t, sc) -> Card.TitleCard(t, match = match[t.key] ?: 0, badge = sc.badge) })
        }
        if (s != Section.SHOWS) criticRow(Kind.MOVIE, "critics-films", "Must-watch films · critics' picks")
        if (s != Section.MOVIES) criticRow(Kind.SHOW, "critics-tv", "Must-watch TV · critics' picks")

        // "Because you watched" for your two most recent titles
        val exclude = profile.watched
        for (w in history.filter { s == Section.HOME || (s == Section.MOVIES) == (it.kind == Kind.MOVIE) }.take(2)) {
            val seed = Catalog.title(w.key) ?: continue
            val similar = Recommender.similar(seed, pool, exclude, 20, Catalog.stats, w.genres)
            if (similar.size >= 4) rows += Row("because:${w.key}", "Because you watched ${w.name}", similar.map { card(it) })
        }

        if (s == Section.HOME) {
            liveRow?.let { rows.add(minOf(rows.size, if (cont.isNotEmpty()) 1 else 0), it) }
            val mine = prefs.myList.mapNotNull { Catalog.title(it) }
            if (mine.isNotEmpty()) rows += Row("mylist", "My List", mine.map { card(it) })
        }

        val movies = if (s == Section.SHOWS) emptyList() else Catalog.movies
        val shows = if (s == Section.MOVIES) emptyList() else Catalog.shows

        val idx = Catalog.index
        if (movies.isNotEmpty()) {
            rows += Row("new-movies", "New films", idx.newestMovies.map { card(it) })
            idx.topMovies.takeIf { it.size >= 5 }?.let { rows += Row("top-movies", "Critically acclaimed films", it.map { t -> card(t) }) }
        }
        if (shows.isNotEmpty()) {
            rows += Row("new-shows", "New and updated series", idx.newestShows.map { card(it) })
            idx.topShows.takeIf { it.size >= 5 }?.let { rows += Row("top-shows", "Top rated TV", it.map { t -> card(t) }) }
        }

        if (s == Section.HOME) {
            val lib = Library.data
            val favs = prefs.favourites
            if (lib != null && favs.isNotEmpty()) {
                val chans = lib.channels.filter { it.key in favs }
                if (chans.isNotEmpty()) rows += Row("fav-channels", "Your channels", chans.map { Card.ChannelCard(it) }, RowStyle.WIDE)
            }
            // A few genre rows, led by the genres you watch most.
            val counts = idx.byGenre.mapValues { it.value.size }
            val liked = profile.genres.entries.sortedByDescending { it.value }.map { it.key }
            val genres = counts.keys.sortedWith(
                compareBy<String> { g -> liked.indexOf(Recommender.genreKey(g)).let { if (it < 0) Int.MAX_VALUE else it } }
                    .thenByDescending { counts[it] ?: 0 }
            ).filter { (counts[it] ?: 0) >= 8 }.take(5)
            for (g in genres) {
                val list = idx.byGenre[g].orEmpty().take(40)
                rows += Row("genre:$g", g, list.map { card(it) })
            }
        } else {
            val cats = if (s == Section.MOVIES) Catalog.movieCategories else Catalog.showCategories
            for (c in cats.take(40)) {
                val list = Catalog.inCategory(if (s == Section.MOVIES) Kind.MOVIE else Kind.SHOW, c.key).take(40)
                if (list.size >= 3) rows += Row("cat:${c.key}", c.name, list.map { card(it) })
            }
        }

        val feat = picks.firstOrNull { it.first.backdrop != null }?.let { Featured(it.first, "Top pick for you", match[it.first.key] ?: 0) }
            ?: picks.firstOrNull()?.let { Featured(it.first, "Top pick for you", match[it.first.key] ?: 0) }
            ?: (newestOf(s).filter { it.backdrop != null }.ifEmpty { newestOf(s) }).take(8).randomOrNull()
                ?.let { Featured(it, if (it.kind == Kind.MOVIE) "New film" else "New series", 0) }
        return rows to feat
    }

    /** Swaps in TMDB's "if you liked this" picks (only titles you can play) when a key is set. */
    private fun upgradeBecauseRows(rows: List<Row>) {
        if (prefs.tmdbKey.isBlank()) return
        val targets = rows.filter { it.id.startsWith("because:") }
        if (targets.isEmpty()) return
        val history = History.entries(prefs)
        Bg.run {
            for (row in targets) {
                val key = row.id.removePrefix("because:")
                val t = Catalog.title(key) ?: continue
                val hit = Meta.tmdb(prefs, t) ?: continue
                val recs = Meta.tmdbRecommendations(prefs, t.kind, hit.id)
                val owned = recs.mapNotNull { r -> Catalog.find(r.kind, r.id, r.title, r.year) }
                    .filter { o -> history.none { it.key == o.key } }
                    .distinctBy { it.key }
                if (owned.size < 3) continue
                val merged = (owned + row.cards.mapNotNull { (it as? Card.TitleCard)?.title }).distinctBy { it.key }.take(40)
                val newRow = row.copy(cards = merged.map { Card.TitleCard(it) })
                Bg.ui { if (!isFinishing) rowsAdapter.update(newRow) }
            }
        }
    }

    // ------------------------------------------------------------------ billboard

    private val heroTask = Runnable { pendingHero?.invoke() }
    private var pendingHero: (() -> Unit)? = null

    override fun onCardFocused(card: Card) {
        handler.removeCallbacks(heroTask)
        pendingHero = {
            when (card) {
                is Card.TitleCard -> showHero(card.title, rowTitleFor(card), card.match)
                is Card.ChannelCard -> showChannelHero(card.channel)
                is Card.GameCard -> showGameHero(card.game)
            }
        }
        handler.postDelayed(heroTask, 260)
    }

    private fun rowTitleFor(card: Card): String =
        rowsAdapter.rows.firstOrNull { r -> r.cards.any { it.id == card.id } }?.title ?: ""

    private fun showHero(t: Title, kicker: String, match: Int) {
        Motion.swapText(heroKicker, kicker)
        if (heroShowing == t.key) return
        heroShowing = t.key
        Motion.swapText(heroTitle, t.name)
        val bits = ArrayList<String>()
        t.year?.let { bits += it }
        bits += if (t.kind == Kind.MOVIE) "Film" else "Series"
        if (t.genres.isNotEmpty()) bits += t.genres.take(3).joinToString(", ")
        t.rating?.let { bits += "★ %.1f".format(it) }
        CriticPicks.scoreOf(t)?.let { bits += it.line }
        Motion.swapText(heroMeta, bits.joinToString("   ·   ")) {
            heroMatch.visibility = if (match > 0) View.VISIBLE else View.GONE
            heroMatch.text = "$match% match"
        }
        Motion.swapText(heroPlot, t.plot ?: "")
        heroScores.removeAllViews()
        if (featured?.title?.key == t.key) heroPlayText.text = playLabel(t)

        // Wide picture, plot and critic scores can need a network call: fetch after a short dwell.
        val key = t.key
        Bg.run {
            val provider = Meta.provider(prefs, t)
            val url = t.backdrop ?: provider?.backdrop ?: Meta.tmdb(prefs, t)?.backdrop ?: t.poster
            Bg.ui {
                if (heroShowing != key) return@ui
                setBackdrop(url)
                if (t.plot == null && provider?.plot != null) Motion.swapText(heroPlot, provider.plot)
            }
            if (prefs.omdbKey.isNotBlank()) {
                val sc = Meta.scores(prefs, t)
                Bg.ui { if (heroShowing == key && sc != null) showScoreChips(sc) }
            }
        }
    }

    private fun showScoreChips(sc: Scores) {
        heroScores.removeAllViews()
        scoreChips(this, heroScores, sc)
        heroScores.alpha = 0f
        heroScores.animate().alpha(1f).setDuration(300).start()
    }

    private fun showChannelHero(g: ChannelGroup) {
        heroShowing = "c:" + g.key
        Motion.swapText(heroKicker, "Live channel")
        Motion.swapText(heroTitle, g.name)
        Motion.swapText(heroMeta, g.badges) { heroMatch.visibility = View.GONE }
        Motion.swapText(heroPlot, "Press OK to watch. Hold OK to remove it from your channels.")
        heroScores.removeAllViews()
    }

    private fun showGameHero(game: Game) {
        heroShowing = "g:" + game.id
        Motion.swapText(heroKicker, if (game.state == GameState.LIVE) "Live now  ·  ${game.league.name}" else game.league.name)
        Motion.swapText(heroTitle, game.title)
        val score = if (game.headToHead && game.state != GameState.UPCOMING) "${game.home!!.score ?: "-"} – ${game.away!!.score ?: "-"}   ·   " else ""
        Motion.swapText(heroMeta, score + game.detail) { heroMatch.visibility = View.GONE }
        Motion.swapText(heroPlot, if (game.broadcasts.isNotEmpty()) "Broadcast on ${game.broadcasts.joinToString(", ")}. Press OK to find it in your channels." else "Press OK to find it in your channels.")
        heroScores.removeAllViews()
    }

    private fun setBackdrop(url: String?) {
        if (url == currentBackdrop) return
        currentBackdrop = url
        val back = backdrops[1 - front]
        val old = backdrops[front]
        if (url == null) {
            old.animate().alpha(0f).setDuration(500).start()
            return
        }
        back.load(url) {
            listener(onSuccess = { _, _ ->
                if (currentBackdrop != url) return@listener
                front = 1 - front
                back.animate().cancel()
                back.alpha = 0f
                back.scaleX = 1f; back.scaleY = 1f
                // A short settle as it fades in; nothing keeps animating afterwards.
                back.scaleX = 1.03f; back.scaleY = 1.03f
                back.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(650).setInterpolator(Motion.settle).withLayer().start()
                old.animate().alpha(0f).setDuration(650).start()
            })
        }
    }

    // ------------------------------------------------------------------ actions

    override fun onCardClicked(card: Card) {
        when (card) {
            is Card.TitleCard -> {
                if (card.progress >= 0f) resume(card) else Playback.openDetails(this, card.title)
            }
            is Card.ChannelCard -> {
                val keys = rowsAdapter.rows.firstOrNull { it.id == "fav-channels" }?.cards
                    ?.mapNotNull { (it as? Card.ChannelCard)?.channel?.key } ?: emptyList()
                Playback.playChannel(this, card.channel.key, keys)
            }
            is Card.GameCard -> Playback.watchGame(this, card.game)
        }
    }

    override fun onCardLongClicked(card: Card) {
        when (card) {
            is Card.TitleCard -> {
                val added = prefs.toggleMyList(card.title.key)
                Toast.makeText(this, if (added) "Added to My List" else "Removed from My List", Toast.LENGTH_SHORT).show()
                if (section == Section.MYLIST) render(keepFocus = true)
            }
            is Card.ChannelCard -> {
                prefs.favourites = prefs.favourites - card.channel.key
                Toast.makeText(this, "Removed ${card.channel.name} from your channels", Toast.LENGTH_SHORT).show()
                render(keepFocus = true)
            }
            else -> {}
        }
    }

    private fun resume(card: Card.TitleCard) {
        val t = card.title
        if (t.kind == Kind.MOVIE) Playback.playMovie(this, t)
        else Playback.playShow(this, t, card.episodeIndex.coerceAtLeast(0)) { e ->
            Toast.makeText(this, XtreamApi.friendlyError(e), Toast.LENGTH_LONG).show()
        }
    }

    private fun play(t: Title) {
        val w = History.entries(prefs).firstOrNull { it.key == t.key }
        if (t.kind == Kind.MOVIE) Playback.playMovie(this, t)
        else Playback.playShow(this, t, w?.episodeIndex?.coerceAtLeast(0) ?: 0) { e ->
            Toast.makeText(this, XtreamApi.friendlyError(e), Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------------------------ keys

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val focus = currentFocus
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU -> {
                    SettingsDialog.show(this) { reload() }; return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> if (focus != null && !isIn(rail, focus)) {
                    // Only ◀ from the page (or Back) opens the menu, and it opens on the page you're on.
                    val next = focus.focusSearch(View.FOCUS_LEFT)
                    if (next == null || isIn(rail, next)) {
                        railAllowed = true
                        (nav.firstOrNull { it.view.isSelected }?.view ?: nav[1].view).requestFocus()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_UP -> if (focus != null && !isIn(rail, focus)) {
                    val down = event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                    // Between rows: straight up or down, onto your place in that row.
                    if (isIn(rowsView, focus)) {
                        if (Rows.moveVertical(rowsView, rowsAdapter, focus, down)) return true
                        if (!down) { heroPlay.takeIf { featured != null }?.requestFocus(); return true }
                        return true
                    }
                    val next = focus.focusSearch(if (down) View.FOCUS_DOWN else View.FOCUS_UP)
                    if (next == null || isIn(rail, next)) {
                        when {
                            down && isIn(heroButtons, focus) -> firstRowCard()?.requestFocus()
                            !down && isIn(rowsView, focus) && featured != null -> heroPlay.requestFocus()
                        }
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (railOpen) {
                    (lastContentFocus?.takeIf { it.isAttachedToWindow && it.isShown } ?: heroPlay).requestFocus()
                    return true
                }
                KeyEvent.KEYCODE_BACK -> {
                    when {
                        railOpen -> {
                            if (section != Section.HOME) {
                                switchSection(Section.HOME); return true
                            }
                            return super.dispatchKeyEvent(event)
                        }
                        focus != null && isIn(rowsView, focus) && featured != null -> {
                            // Back from the rows jumps to the top, like the big streaming apps.
                            rowsView.smoothScrollToPosition(0)
                            heroPlay.requestFocus()
                            return true
                        }
                        else -> {
                            railAllowed = true
                            nav.firstOrNull { it.view.isSelected }?.view?.requestFocus()
                            return true
                        }
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}

/** Critic score chips: Tomatometer, Metascore, IMDb. Shared by the billboard and details page. */
fun scoreChips(activity: AppCompatActivity, into: ViewGroup, sc: Scores) {
    fun chip(text: String, color: Int?) {
        val tv = LayoutInflater.from(activity).inflate(R.layout.item_score_chip, into, false) as TextView
        tv.text = text
        if (color != null) tv.setTextColor(ContextCompat.getColor(activity, color))
        into.addView(tv)
    }
    sc.rottenTomatoes?.let { v ->
        val pct = v.trimEnd('%').toIntOrNull() ?: 0
        chip("Tomatometer $v", if (pct >= 60) R.color.fresh else R.color.tomato)
    }
    sc.metacritic?.let { v ->
        val n = v.toIntOrNull() ?: 0
        chip("Metascore $v", if (n >= 61) R.color.fresh else if (n >= 40) R.color.gold else R.color.tomato)
    }
    sc.imdb?.let { chip("IMDb $it", R.color.gold) }
    sc.rated?.let { chip(it, null) }
}
