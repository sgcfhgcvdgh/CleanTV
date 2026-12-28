package com.cleantv.app

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * Live TV player.
 *  OK / Menu   -> options (quality, player, audio, subtitles, picture, stream type, favourite, reload)
 *  ◀           -> channel list with what's on
 *  ▲ / ▼       -> previous / next channel
 *  ▶ / Info    -> info bar (now and next)
 *
 * It watches itself: if the picture freezes or the stream stalls it reconnects; if ExoPlayer keeps
 * freezing it moves to VLC; then it tries other qualities and the other stream type.
 */
class PlayerActivity : AppCompatActivity(), LiveEngine.Listener {

    companion object {
        const val EXTRA_KEY = "key"
        const val EXTRA_LIST = "list"
        /** Opened from the Live TV preview: take its player over, and hand it back on Back. */
        const val EXTRA_FROM_LIVE = "fromLive"

        private const val FROZEN_MS = 6_000L
        private const val STALLED_MS = 15_000L
        private const val STEADY_MS = 60_000L
    }

    private lateinit var prefs: Prefs
    private lateinit var api: XtreamApi
    private lateinit var playerView: PlayerView
    private lateinit var vlcLayout: VLCVideoLayout
    private lateinit var overlay: View
    private lateinit var overlayLogo: ImageView
    private lateinit var overlayName: TextView
    private lateinit var overlayQuality: TextView
    private lateinit var overlayPos: TextView
    private lateinit var nowTime: TextView
    private lateinit var nowTitle: TextView
    private lateinit var nowProgress: ProgressBar
    private lateinit var nowDesc: TextView
    private lateinit var nextText: TextView
    private lateinit var loading: ProgressBar
    private lateinit var tuning: View
    private lateinit var freeze: android.widget.ImageView
    private var leaving = false
    private lateinit var tuningLogo: ImageView
    private lateinit var tuningName: TextView
    private lateinit var errorText: TextView
    private lateinit var toast: TextView
    private lateinit var listPanel: LinearLayout
    private lateinit var channelList: RecyclerView
    private lateinit var listAdapter: ChannelListAdapter

    private var engine: LiveEngine? = null
    /** Which engine this session uses (starts from Settings, may switch itself). */
    private var engineType = LiveEngine.VLC
    private var keys: List<String> = emptyList()
    private var index = 0
    private var group: ChannelGroup? = null
    private var order: List<Variant> = emptyList()
    private var current: Variant? = null
    private val failed = HashSet<Int>()
    private var reachedReady = false
    private var dialog: AlertDialog? = null

    /** Stream type for this session; flips automatically if one type keeps failing. */
    private var hls = false
    private var retries = 0
    private var recoveries = 0

    // Watchdog state
    private var lastFrames = -1
    private var lastAudio = -1
    private var quietSince = 0L
    private var lastPos = -1L
    private var stuckSince = 0L
    private var bufferingSince = 0L
    private var readySince = 0L

    private val handler = Handler(Looper.getMainLooper())
    private val hideOverlay = Runnable { overlay.animate().alpha(0f).setDuration(400).start() }
    private val hideToast = Runnable { toast.animate().alpha(0f).setDuration(300).start() }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        prefs = Prefs(this)
        api = XtreamApi(prefs.server, prefs.username, prefs.password)
        hls = prefs.useHls
        engineType = prefs.liveEngine
        playerView = findViewById(R.id.playerView)
        vlcLayout = findViewById(R.id.vlcLayout)
        overlay = findViewById(R.id.overlay)
        overlayLogo = findViewById(R.id.overlayLogo)
        overlayName = findViewById(R.id.overlayName)
        overlayQuality = findViewById(R.id.overlayQuality)
        overlayPos = findViewById(R.id.overlayPos)
        nowTime = findViewById(R.id.nowTime)
        nowTitle = findViewById(R.id.nowTitle)
        nowProgress = findViewById(R.id.nowProgress)
        nowDesc = findViewById(R.id.nowDesc)
        nextText = findViewById(R.id.next)
        loading = findViewById(R.id.loading)
        tuning = findViewById(R.id.tuning)
        freeze = findViewById(R.id.freeze)
        tuningLogo = findViewById(R.id.tuningLogo)
        tuningName = findViewById(R.id.tuningName)
        errorText = findViewById(R.id.errorText)
        toast = findViewById(R.id.toast)
        listPanel = findViewById(R.id.listPanel)
        channelList = findViewById(R.id.channelList)

        playerView.useController = false
        playerView.isFocusable = false

        val key = intent.getStringExtra(EXTRA_KEY)
        keys = intent.getStringArrayListExtra(EXTRA_LIST) ?: arrayListOf()
        val g = key?.let { Library.channel(it) }
        if (g == null) {
            finish()
            return
        }
        if (keys.isEmpty()) keys = listOf(g.key)
        index = keys.indexOf(key).coerceAtLeast(0)

        listAdapter = ChannelListAdapter(
            prefs,
            onClick = { ch ->
                hideList()
                val i = keys.indexOf(ch.key)
                if (i >= 0) index = i
                if (ch.key != group?.key) openChannel(ch)
            },
            onLongClick = { ch -> toggleFavourite(ch) },
        )
        channelList.layoutManager = LinearLayoutManager(this)
        channelList.itemAnimator = null
        channelList.adapter = listAdapter

        openChannel(g)
    }

    override fun onStart() {
        super.onStart()
        val handed = if (engine == null) EngineHandoff.take(group?.key) else null
        if (handed != null) {
            adopt(handed)
        } else {
            if (engine == null) createEngine()
            engine?.start()
            current?.let { playVariant(it, announce = false, tune = true) }
        }
        handler.postDelayed(watchdog, 2_000)
    }

    override fun onStop() {
        handler.removeCallbacks(watchdog)
        engine?.release()
        engine = null
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        dialog?.dismiss()
        super.onDestroy()
    }

    /** Takes over the Live TV preview's player as it is: already playing, nothing to reload. */
    private fun adopt(t: EngineHandoff.Taken) {
        val e = t.engine
        engine = e
        engineType = if (e is VlcEngine) LiveEngine.VLC else LiveEngine.EXO
        e.listener = this
        if (e is VlcEngine) { playerView.visibility = View.GONE; e.moveTo(vlcLayout) } else { vlcLayout.visibility = View.GONE; e.moveTo(playerView) }
        e.setAspect(prefs.aspect)
        FrameFreeze.showUntilPlaying(freeze, e)
        hls = t.hls
        order.firstOrNull { it.stream.id == t.streamId }?.let { current = it }
        resetWatchdog()
        reachedReady = e.isReady
        if (reachedReady) readySince = SystemClock.elapsedRealtime()
        tuning.visibility = View.GONE
        loading.visibility = if (e.isBuffering) View.VISIBLE else View.GONE
        updateOverlay()
    }

    /** Back to Live TV: copy the picture first, so the preview shows it while the player moves back. */
    override fun finish() {
        val e = engine
        if (leaving || e == null || !intent.getBooleanExtra(EXTRA_FROM_LIVE, false)) {
            super.finish()
            overridePendingTransition(0, 0)
            return
        }
        leaving = true
        FrameFreeze.capture(window.decorView) {
            super.finish()
            overridePendingTransition(0, 0)
        }
    }

    override fun onPause() {
        // Back to the Live TV list: hand the player back to the preview, still playing.
        val e = engine
        val g = group
        val v = current
        if (isFinishing && intent.getBooleanExtra(EXTRA_FROM_LIVE, false) && e != null && g != null && v != null) {
            handler.removeCallbacks(watchdog)
            EngineHandoff.give(e, g.key, v.stream.id, hls)
            engine = null
        }
        super.onPause()
    }

    private fun createEngine() {
        engine = runCatching {
            if (engineType == LiveEngine.VLC) VlcEngine(this, vlcLayout, this) else ExoEngine(this, playerView, this)
        }.getOrElse {
            // VLC couldn't start on this device: use ExoPlayer instead.
            engineType = LiveEngine.EXO
            ExoEngine(this, playerView, this)
        }
        if (engineType == LiveEngine.VLC) playerView.visibility = View.GONE else vlcLayout.visibility = View.GONE
        engine?.setAspect(prefs.aspect)
    }

    private fun switchEngine(type: Int, why: String?) {
        if (type == engineType && engine != null) return
        engine?.release()
        engine = null
        engineType = type
        createEngine()
        engine?.start()
        why?.let { say(it) }
        failed.clear(); retries = 0; recoveries = 0
        current?.let { playVariant(it, announce = true) }
    }

    // ------------------------------------------------------------------ engine events

    override fun onReady() {
        handler.removeCallbacks(showSpinner)
        loading.visibility = View.GONE
        reachedReady = true
        errorText.visibility = View.GONE
        if (readySince == 0L) readySince = SystemClock.elapsedRealtime()
        updateOverlay()
    }

    override fun onBuffering() {
        // The tuning card already says it's loading; mid-play, only a stall longer than a blink shows the spinner.
        if (tuning.visibility != View.VISIBLE) {
            handler.removeCallbacks(showSpinner)
            handler.postDelayed(showSpinner, 700)
        }
    }

    private val showSpinner = Runnable { if (engine?.isBuffering == true) loading.visibility = View.VISIBLE }

    // ---- Tuning card: hides the picture until frames are flowing smoothly, then fades away ----

    private var tuneStartFrames = -1
    private var tuneDeadline = 0L

    private fun showTuning(g: ChannelGroup) {
        tuningName.text = g.name
        if (g.icon != null) tuningLogo.load(g.icon) else { tuningLogo.dispose(); tuningLogo.setImageResource(R.drawable.ic_tv) }
        handler.removeCallbacks(revealCheck)
        tuning.animate().cancel()
        tuning.alpha = 1f
        tuning.visibility = View.VISIBLE
        loading.visibility = View.GONE
        tuneStartFrames = -1
        tuneDeadline = SystemClock.elapsedRealtime() + 8_000
        handler.postDelayed(revealCheck, 150)
    }

    private val revealCheck = object : Runnable {
        override fun run() {
            val e = engine ?: return
            val frames = e.framesShown()
            if (e.isReady && tuneStartFrames < 0) tuneStartFrames = frames.coerceAtLeast(0)
            // A few frames in a row means the picture is moving smoothly, not stuck on its first frame.
            val flowing = e.isReady && (frames < 0 || frames - tuneStartFrames >= 4 || !e.hasVideo())
            if (flowing || SystemClock.elapsedRealtime() > tuneDeadline) {
                tuning.animate().alpha(0f).setDuration(280).withEndAction { tuning.visibility = View.GONE }.start()
            } else handler.postDelayed(this, 150)
        }
    }

    override fun onEnded() {
        // A live stream "ending" means the connection dropped: reconnect.
        current?.let { playVariant(it, announce = false) }
    }

    override fun onTracksChanged() = updateOverlay()

    override fun onError(behindLive: Boolean) {
        val cur = current ?: return
        // Fell too far behind the live edge: jump back to live.
        if (behindLive) {
            engine?.jumpToLive()
            return
        }
        // It was playing, or this is the first hiccup: reconnect a few times with a growing pause.
        if (retries < 3 && (reachedReady || retries == 0)) {
            retries++
            loading.visibility = View.VISIBLE
            handler.postDelayed({ if (current == cur) playVariant(cur, announce = false) }, 800L * retries)
            return
        }
        nextOption(cur, "${cur.label} won't play")
    }

    // ------------------------------------------------------------------ playing

    private fun openChannel(g: ChannelGroup) {
        group = g
        failed.clear()
        retries = 0
        recoveries = 0
        hls = prefs.useHls
        order = ChannelGrouper.playOrder(g, prefs.defaultQuality)
        current = order.firstOrNull()
        errorText.visibility = View.GONE
        current?.let { if (engine != null) playVariant(it, announce = true) }
        updateOverlay()
        showOverlay()
        loadGuide(g)
    }

    /** [tune]: a new start (new channel or version): cover the picture until it's flowing. */
    private fun playVariant(v: Variant, announce: Boolean, tune: Boolean = announce) {
        FrameFreeze.clear(freeze)
        current = v
        reachedReady = false
        resetWatchdog()
        if (tune) group?.let { showTuning(it) }
        engine?.play(api.streamUrl(v.stream.id, hls), hls)
        updateOverlay()
        if (announce) showOverlay()
    }

    /** Moves on to the next thing worth trying: another quality, then the other stream type. */
    private fun nextOption(cur: Variant, why: String) {
        failed += cur.stream.id
        retries = 0
        val next = order.firstOrNull { it.stream.id !in failed }
        when {
            next != null -> {
                say("$why – trying ${next.label}")
                playVariant(next, announce = true)
            }
            hls == prefs.useHls -> {
                // Every quality failed one way: try them all again the other way.
                hls = !hls
                failed.clear()
                val first = order.firstOrNull() ?: return
                say("$why – trying ${if (hls) "HLS" else "MPEG-TS"}")
                playVariant(first, announce = true)
            }
            else -> {
                loading.visibility = View.GONE
                errorText.visibility = View.VISIBLE
                errorText.text = "This channel isn't working right now.\n\n" +
                    "Press OK for options, or ▲ ▼ to change channel."
            }
        }
    }

    // ------------------------------------------------------------------ watchdog

    private fun resetWatchdog() {
        lastFrames = -1; lastAudio = -1; quietSince = 0L; lastPos = -1L; stuckSince = 0L; bufferingSince = 0L; readySince = 0L
    }

    /**
     * Every 2 seconds: is the picture actually moving? A frozen frame while the player says it's
     * playing, or endless buffering, gets the stream reconnected.
     */
    private val watchdog = object : Runnable {
        override fun run() {
            val e = engine
            if (e != null && !isFinishing) {
                val now = SystemClock.elapsedRealtime()
                when {
                    e.isReady -> {
                        bufferingSince = 0L
                        val frames = e.framesShown()
                        val pos = e.positionMs()
                        val moving = if (e.hasVideo() && frames >= 0) frames != lastFrames else pos != lastPos
                        if (!moving && (lastFrames != -1 || lastPos != -1L)) {
                            if (stuckSince == 0L) stuckSince = now
                            else if (now - stuckSince > FROZEN_MS) recover("The picture froze")
                        } else stuckSince = 0L
                        lastFrames = frames
                        lastPos = pos
                        // Sound: the picture can carry on while the audio has silently stopped.
                        val audio = e.audioPlayed()
                        if (moving && e.hasAudio() && lastAudio > 0 && audio == lastAudio) {
                            if (quietSince == 0L) quietSince = now
                            else if (now - quietSince > 3_000L && now - quietSince < 5_000L) (e as? VlcEngine)?.nudgeAudio()
                            else if (now - quietSince >= 5_000L) { quietSince = 0L; recover("The sound dropped") }
                        } else quietSince = 0L
                        lastAudio = audio
                        // Playing smoothly for a minute: forget earlier trouble.
                        if (readySince > 0 && now - readySince > STEADY_MS) recoveries = 0
                    }
                    e.isBuffering -> {
                        if (bufferingSince == 0L) bufferingSince = now
                        else if (now - bufferingSince > STALLED_MS) recover("The stream stalled")
                    }
                    else -> {
                        bufferingSince = 0L; stuckSince = 0L
                    }
                }
            }
            handler.postDelayed(this, 2_000)
        }
    }

    private fun recover(why: String) {
        val cur = current ?: return
        recoveries++
        resetWatchdog()
        when {
            // ExoPlayer freezing again on the same stream: VLC copes with these far better.
            recoveries >= 2 && engineType == LiveEngine.EXO -> switchEngine(LiveEngine.VLC, "$why – switching to the VLC player")
            recoveries <= 2 -> {
                say("$why – reconnecting")
                playVariant(cur, announce = false)
            }
            else -> {
                recoveries = 0
                nextOption(cur, why)
            }
        }
    }

    // ------------------------------------------------------------------ options

    private class Opt(val label: String, val action: () -> Unit)

    private fun showOptions() {
        val g = group ?: return
        val e = engine
        val fav = prefs.favourites.contains(g.key)
        val audio = e?.audioTracks() ?: emptyList()
        val subs = e?.subtitleTracks() ?: emptyList()
        val items = ArrayList<Opt>()
        items += Opt("Quality: ${current?.label ?: "-"}" + if (g.variants.size > 1) "  (${g.variants.size} versions)" else "") { pickQuality() }
        items += Opt("Player: ${if (engineType == LiveEngine.VLC) "VLC" else "ExoPlayer"}") {
            val type = if (engineType == LiveEngine.VLC) LiveEngine.EXO else LiveEngine.VLC
            prefs.liveEngine = type
            switchEngine(type, "Switched to ${if (type == LiveEngine.VLC) "VLC" else "ExoPlayer"}")
        }
        if (audio.size > 1) items += Opt("Audio: ${audio.firstOrNull { it.selected }?.label ?: "Auto"}") { pickTrack(true, audio) }
        if (subs.isNotEmpty()) items += Opt("Subtitles: ${if (e?.subtitlesOff() != false) "Off" else subs.firstOrNull { it.selected }?.label ?: "On"}") { pickTrack(false, subs) }
        items += Opt("Picture: ${aspectName(prefs.aspect)}") { pickAspect() }
        items += Opt("Stream type: ${if (hls) "HLS (.m3u8)" else "MPEG-TS (.ts)"}") {
            hls = !hls
            prefs.useHls = hls
            failed.clear()
            current?.let { playVariant(it, announce = true) }
        }
        items += Opt(if (fav) "Remove from favourites" else "Add to favourites") { toggleFavourite(g) }
        items += Opt("Reload channel") {
            failed.clear(); retries = 0; recoveries = 0
            current?.let { playVariant(it, announce = true) }
        }
        items += Opt("Channel list") { showList() }
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle(g.name)
            .setItems(items.map { it.label }.toTypedArray()) { _, which -> items[which].action() }
            .show()
    }

    private fun pickQuality() {
        val g = group ?: return
        val variants = g.variants
        val labels = variants.map { v ->
            buildString {
                append(v.label)
                if (v == current) append("   ● playing")
                else if (v.stream.id in failed) append("   (didn't play)")
            }
        }.toTypedArray()
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle(if (variants.size > 1) "${g.name} – quality" else "${g.name} – only one version")
            .setSingleChoiceItems(labels, (current?.let { variants.indexOf(it) } ?: 0).coerceAtLeast(0)) { d, which ->
                d.dismiss()
                val v = variants[which]
                failed.remove(v.stream.id)
                errorText.visibility = View.GONE
                playVariant(v, announce = true)
            }
            .show()
    }

    private fun pickTrack(audio: Boolean, list: List<EngineTrack>) {
        val e = engine ?: return
        val allowOff = !audio
        val labels = (if (allowOff) listOf("Off") else emptyList()) + list.map { it.label }
        val selected = list.indexOfFirst { it.selected }
        val sel = if (allowOff) (if (e.subtitlesOff()) 0 else selected + 1) else selected.coerceAtLeast(0)
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle(if (audio) "Audio" else "Subtitles")
            .setSingleChoiceItems(labels.toTypedArray(), sel.coerceAtLeast(0)) { d, which ->
                d.dismiss()
                if (audio) e.selectAudio(list[which])
                else e.selectSubtitle(if (which == 0) null else list[which - 1])
            }
            .show()
    }

    private fun aspectName(a: Int) = when (a) { 1 -> "Zoom to fill"; 2 -> "Stretch"; else -> "Fit" }

    private fun pickAspect() {
        val labels = arrayOf("Fit (whole picture)", "Zoom to fill (crops edges)", "Stretch")
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setTitle("Picture")
            .setSingleChoiceItems(labels, prefs.aspect) { d, which ->
                d.dismiss()
                prefs.aspect = which
                engine?.setAspect(which)
            }
            .show()
    }

    private fun toggleFavourite(g: ChannelGroup) {
        val favs = prefs.favourites.toMutableSet()
        val added = favs.add(g.key)
        if (!added) favs.remove(g.key)
        prefs.favourites = favs
        say(if (added) "Added ${g.name} to favourites" else "Removed ${g.name} from favourites")
        listAdapter.refresh(g.key)
    }

    // ------------------------------------------------------------------ channel list

    private fun showList() {
        val list = keys.mapNotNull { Library.channel(it) }
        if (list.isEmpty()) return
        listAdapter.submit(list)
        findViewById<TextView>(R.id.listTitle).text = "Channels  ·  ${list.size}"
        hideOverlayNow()
        listPanel.visibility = View.VISIBLE
        listPanel.translationX = -Motion.dp(this, 60f)
        listPanel.alpha = 0f
        listPanel.animate().translationX(0f).alpha(1f).setDuration(260).setInterpolator(Motion.settle).start()
        val i = list.indexOfFirst { it.key == group?.key }.coerceAtLeast(0)
        (channelList.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(i, Motion.dp(channelList, 160f))
        channelList.post { channelList.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus() }
    }

    private fun hideList() {
        if (listPanel.visibility != View.VISIBLE) return
        listPanel.animate().translationX(-Motion.dp(this, 60f)).alpha(0f).setDuration(200)
            .withEndAction { listPanel.visibility = View.GONE }.start()
    }

    private val listOpen get() = listPanel.visibility == View.VISIBLE

    private fun changeChannel(delta: Int) {
        if (keys.size < 2) return
        repeat(keys.size) {
            index = (index + delta + keys.size) % keys.size
            val g = Library.channel(keys[index])
            if (g != null) {
                openChannel(g)
                return
            }
        }
    }

    // ------------------------------------------------------------------ info bar

    private fun updateOverlay() {
        val g = group ?: return
        overlayName.text = g.name
        val bits = ArrayList<String>()
        current?.label?.let { bits += it }
        engine?.videoInfo()?.let { bits += it }
        bits += if (hls) "HLS" else "TS"
        bits += if (engineType == LiveEngine.VLC) "VLC" else "ExoPlayer"
        if (g.variants.size > 1) bits += "${g.variants.size} versions"
        overlayQuality.text = bits.joinToString("  ·  ")
        overlayPos.text = if (keys.size > 1) "${index + 1} / ${keys.size}" else ""
        if (g.icon != null) overlayLogo.load(g.icon) else { overlayLogo.dispose(); overlayLogo.setImageDrawable(null) }
    }

    private fun loadGuide(g: ChannelGroup) {
        nowTime.text = ""
        nowTitle.text = ""
        nowDesc.text = ""
        nextText.text = ""
        nowProgress.visibility = View.INVISIBLE
        Epg.fetch(prefs, g) { list ->
            if (group?.key != g.key) return@fetch
            val now = System.currentTimeMillis()
            val cur = list.firstOrNull { it.start <= now && it.end > now }
            val next = list.firstOrNull { it.start >= (cur?.end ?: now) }
            if (cur != null) {
                nowTime.text = "${Epg.time(cur.start)} – ${Epg.time(cur.end)}"
                nowTitle.text = cur.title
                nowDesc.text = cur.description ?: ""
                nowProgress.visibility = View.VISIBLE
                nowProgress.progress = Epg.progress(cur, now)
            } else if (list.isEmpty()) nowTitle.text = "No guide information"
            nextText.text = next?.let { "Next  ${Epg.time(it.start)}  ${it.title}" } ?: ""
        }
    }

    private fun showOverlay() {
        handler.removeCallbacks(hideOverlay)
        overlay.animate().cancel()
        overlay.alpha = 1f
        handler.postDelayed(hideOverlay, 5000)
    }

    private fun hideOverlayNow() {
        handler.removeCallbacks(hideOverlay)
        overlay.animate().alpha(0f).setDuration(150).start()
    }

    private fun say(text: String) {
        toast.text = text
        handler.removeCallbacks(hideToast)
        toast.animate().cancel()
        toast.animate().alpha(1f).setDuration(200).start()
        handler.postDelayed(hideToast, 3500)
    }

    // ------------------------------------------------------------------ keys

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (listOpen) {
            if (event.action == KeyEvent.ACTION_DOWN &&
                (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
            ) {
                hideList(); return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_BACK) return true
            return super.dispatchKeyEvent(event)
        }
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_MENU -> {
                    showOptions(); return true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                    changeChannel(-1); return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_UP -> {
                    changeChannel(1); return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    showList(); return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_INFO -> {
                    updateOverlay(); showOverlay(); return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
