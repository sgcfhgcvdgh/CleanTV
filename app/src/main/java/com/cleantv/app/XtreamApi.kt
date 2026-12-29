package com.cleantv.app

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class ApiException(message: String) : Exception(message)

/** Optional detail the provider sends about a movie or show. */
data class RawMeta(
    val plot: String? = null,
    val genre: String? = null,
    val backdrop: String? = null,
    val rating: Double? = null,
    val year: String? = null,
    val added: Long = 0,
    val ext: String? = null,
    val director: String? = null,
    val cast: String? = null,
    val duration: String? = null,
    val tmdb: String? = null,
    val age: String? = null,
)

class XtreamApi(serverInput: String, private val username: String, private val password: String) {

    val server: String = normalizeServer(serverInput)

    /** Tells one login's saved lists from another's. */
    val account: Int get() = "$server|$username".hashCode()

    companion object {
        const val USER_AGENT = "VLC/3.0.20 LibVLC/3.0.20"

        /** Accepts "example.com:8080", "http://example.com:8080/" or a full get.php / player_api.php link. */
        fun normalizeServer(input: String): String {
            var s = input.trim()
            if (!s.startsWith("http://", true) && !s.startsWith("https://", true)) s = "http://$s"
            val cut = listOf("/player_api.php", "/get.php", "/panel_api.php", "/xmltv.php", "/live/")
                .map { s.indexOf(it, ignoreCase = true) }
                .filter { it > 0 }
                .minOrNull()
            if (cut != null) s = s.substring(0, cut)
            return s.trimEnd('/')
        }

        fun friendlyError(e: Throwable): String = when (e) {
            is ApiException -> e.message ?: "Something went wrong"
            is java.net.UnknownHostException -> "Can't find that server – check the address"
            is java.net.SocketTimeoutException ->
                "Your provider's server took too long to answer. It may be busy or down, or blocking your VPN. " +
                    "Try again in a few minutes, or with the VPN off."
            is java.net.ConnectException -> "Couldn't connect to the server – check the address and port"
            is OutOfMemoryError -> "Your library is too big for this box's memory. Restart the box and try again."
            else -> "Couldn't reach the server (${e.javaClass.simpleName}${e.message?.let { ": $it" } ?: ""})"
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun apiUrl(action: String?): String = buildString {
        append(server).append("/player_api.php?username=").append(enc(username))
        append("&password=").append(enc(password))
        if (action != null) append("&action=").append(action)
    }

    /**
     * Every request to your provider goes through here, at most two at a time and spaced out a
     * little: many providers treat a burst of requests as an attack and stop answering for a while.
     */
    private fun get(url: String, connectMs: Int = 20_000, readMs: Int = 90_000): String {
        Gate.enter()
        try {
            return fetch(url, connectMs, readMs)
        } finally {
            Gate.leave()
        }
    }

    private object Gate {
        private val slots = java.util.concurrent.Semaphore(2, true)
        private val lock = Any()
        private var last = 0L

        fun enter() {
            slots.acquire()
            synchronized(lock) {
                val wait = last + 150 - System.currentTimeMillis()
                if (wait > 0) Thread.sleep(wait)
                last = System.currentTimeMillis()
            }
        }

        fun leave() = slots.release()
    }

    private fun open(url: String, connectMs: Int, readMs: Int): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = connectMs
        conn.readTimeout = readMs
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", USER_AGENT)
        val code = try {
            conn.responseCode
        } catch (e: Exception) {
            conn.disconnect(); throw e
        }
        if (code !in 200..299) {
            conn.disconnect()
            if (code == 401 || code == 403) throw ApiException("Server refused the login (error $code)")
            throw ApiException("Server replied with error $code")
        }
        return conn
    }

    private fun fetch(url: String, connectMs: Int, readMs: Int): String {
        val conn = open(url, connectMs, readMs)
        try {
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** Saves the answer straight to [to], a little at a time. */
    private fun download(url: String, to: File) {
        Gate.enter()
        try {
            val conn = open(url, 20_000, 90_000)
            try {
                conn.inputStream.use { input -> to.outputStream().use { input.copyTo(it, 64 * 1024) } }
            } finally {
                conn.disconnect()
            }
        } finally {
            Gate.leave()
        }
    }

    /** Checks the login. Throws ApiException with a readable message if it fails. */
    fun login() {
        // A busy provider can take a while: one patient retry before giving up.
        val body = try {
            get(apiUrl(null), connectMs = 25_000, readMs = 40_000)
        } catch (e: java.net.SocketTimeoutException) {
            Thread.sleep(2_000)
            get(apiUrl(null), connectMs = 30_000, readMs = 60_000)
        }
        val json = try {
            JSONObject(body)
        } catch (e: Exception) {
            throw ApiException("That doesn't look like an Xtream Codes server")
        }
        val info = json.optJSONObject("user_info")
            ?: throw ApiException("Login failed – check the server address")
        if (info.optInt("auth", 0) != 1) throw ApiException("Wrong username or password")
        val status = info.optString("status", "")
        if (status.isNotEmpty() && !status.equals("Active", ignoreCase = true)) {
            throw ApiException("Account status: $status")
        }
    }

    /** One entry of a provider list: its plain values as text, lists of text as lists. */
    private class Row(private val values: HashMap<String, Any>) {
        operator fun get(key: String): Any? = values[key]
        fun str(key: String): String = values[key] as? String ?: ""
        fun int(key: String, default: Int): Int = str(key).trim().let { it.toIntOrNull() ?: it.toDoubleOrNull()?.toInt() } ?: default
    }

    /**
     * Reads a provider list one entry at a time, straight from the saved file. Big providers send
     * tens of thousands of films: reading the whole answer at once ran small boxes out of memory.
     */
    private fun eachRow(action: String, block: (Row, Int) -> Unit) {
        val url = apiUrl(action)
        // Live channel names carry today's events, so that list is kept for 30 minutes, the rest 12 hours.
        val ttl = if (action == "get_live_streams") 30 * Net.MINUTE else 12 * Net.HOUR
        val file = Net.providerFile(url, ttl) { download(url, it) }
        if (file.length() < 2) return
        // Films and series download side by side but are read one at a time, to keep memory low.
        synchronized(ReadLock) { readRows(file, block) }
    }

    private object ReadLock

    private fun readRows(file: File, block: (Row, Int) -> Unit) {
        JsonReader(file.inputStream().buffered(64 * 1024).reader(Charsets.UTF_8)).use { r ->
            r.isLenient = true
            if (r.peek() != JsonToken.BEGIN_ARRAY) return
            r.beginArray()
            var i = 0
            while (r.hasNext()) {
                if (r.peek() != JsonToken.BEGIN_OBJECT) {
                    r.skipValue(); i++; continue
                }
                val values = HashMap<String, Any>(32)
                r.beginObject()
                while (r.hasNext()) {
                    val name = r.nextName()
                    when (r.peek()) {
                        JsonToken.STRING, JsonToken.NUMBER -> values[name] = r.nextString()
                        JsonToken.BOOLEAN -> values[name] = r.nextBoolean().toString()
                        JsonToken.BEGIN_ARRAY -> {
                            val list = ArrayList<String>()
                            r.beginArray()
                            while (r.hasNext()) {
                                if (r.peek() == JsonToken.STRING || r.peek() == JsonToken.NUMBER) list += r.nextString() else r.skipValue()
                            }
                            r.endArray()
                            values[name] = list
                        }
                        else -> r.skipValue()
                    }
                }
                r.endObject()
                block(Row(values), i)
                i++
            }
        }
    }

    fun forgetLiveList() = Net.forgetProvider(apiUrl("get_live_streams"))

    fun categories(): List<Category> {
        val out = ArrayList<Category>()
        eachRow("get_live_categories") { o, _ -> out += Category(o.str("category_id"), o.str("category_name")) }
        return out
    }

    fun streams(): List<Stream> {
        val out = ArrayList<Stream>()
        eachRow("get_live_streams") { o, i ->
            val id = o.int("stream_id", -1)
            if (id < 0) return@eachRow
            val icon = o.str("stream_icon").takeIf { it.startsWith("http") }
            out += Stream(id, o.str("name"), o.str("category_id"), icon, i)
        }
        return out
    }

    // ---------- TV shows ----------

    fun seriesCategories(): List<Category> {
        val out = ArrayList<Category>()
        eachRow("get_series_categories") { o, _ -> out += Category(o.str("category_id"), o.str("category_name")) }
        return out
    }

    fun series(meta: MutableMap<Int, RawMeta>? = null): List<SeriesItem> {
        val out = ArrayList<SeriesItem>()
        eachRow("get_series") { o, i ->
            val id = o.int("series_id", -1)
            if (id < 0) return@eachRow
            val cover = o.str("cover").takeIf { it.startsWith("http") }
            val tmdb = o.str("tmdb").ifBlank { o.str("tmdb_id") }
            out += SeriesItem(id, o.str("name"), o.str("category_id"), cover, i, tmdb)
            meta?.put(id, rawMeta(o::get))
        }
        return out
    }

    // ---------- Movies ----------

    fun vodCategories(): List<Category> {
        val out = ArrayList<Category>()
        eachRow("get_vod_categories") { o, _ -> out += Category(o.str("category_id"), o.str("category_name")) }
        return out
    }

    /** Movies, shaped like series items so the same duplicate merging can be used. */
    fun vodStreams(meta: MutableMap<Int, RawMeta>): List<SeriesItem> {
        val out = ArrayList<SeriesItem>()
        eachRow("get_vod_streams") { o, i ->
            val id = o.int("stream_id", -1)
            if (id < 0) return@eachRow
            val icon = o.str("stream_icon").takeIf { it.startsWith("http") }
            val tmdb = o.str("tmdb").ifBlank { o.str("tmdb_id") }
            out += SeriesItem(id, o.str("name"), o.str("category_id"), icon, i, tmdb)
            meta[id] = rawMeta(o::get)
        }
        return out
    }

    /** Extra detail for one movie (plot, backdrop, cast...). */
    fun vodInfo(streamId: Int): RawMeta? {
        val body = get(apiUrl("get_vod_info") + "&vod_id=" + streamId).trim()
        if (!body.startsWith("{")) return null
        val info = JSONObject(body).optJSONObject("info") ?: return null
        return rawMeta(info)
    }

    /** Extra detail for one series. */
    fun seriesInfo(seriesId: Int): RawMeta? {
        val body = get(apiUrl("get_series_info") + "&series_id=" + seriesId).trim()
        if (!body.startsWith("{")) return null
        val info = JSONObject(body).optJSONObject("info") ?: return null
        return rawMeta(info)
    }

    /** What's on a channel now and next (titles come base64-encoded from most panels). */
    fun shortEpg(streamId: Int, limit: Int = 4): List<Programme> {
        val body = get(apiUrl("get_short_epg") + "&stream_id=" + streamId + "&limit=" + limit).trim()
        if (!body.startsWith("{")) return emptyList()
        val arr = JSONObject(body).optJSONArray("epg_listings") ?: return emptyList()
        fun text(v: String): String {
            if (v.isBlank()) return ""
            return runCatching {
                String(android.util.Base64.decode(v, android.util.Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull()?.takeIf { it.isNotBlank() && it.none { c -> c == '�' } } ?: v
        }
        val out = ArrayList<Programme>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val start = o.optString("start_timestamp").toLongOrNull()?.times(1000) ?: continue
            val end = (o.optString("stop_timestamp").ifBlank { o.optString("end_timestamp") }).toLongOrNull()?.times(1000) ?: continue
            if (end <= start) continue
            out += Programme(text(o.optString("title")).trim(), text(o.optString("description")).trim().ifBlank { null }, start, end)
        }
        return out.sortedBy { it.start }
    }

    fun movieUrl(id: Int, ext: String): String = "$server/movie/$username/$password/$id.$ext"

    /** All episode files of one series, from get_series_info. Handles the different shapes panels send. */
    fun seriesEpisodes(seriesId: Int): List<EpisodeSource> {
        val body = get(apiUrl("get_series_info") + "&series_id=" + seriesId).trim()
        if (!body.startsWith("{")) return emptyList()
        val json = JSONObject(body)
        val objects = ArrayList<JSONObject>()
        fun collect(a: JSONArray) {
            for (i in 0 until a.length()) {
                val item = a.opt(i)
                if (item is JSONObject) objects += item else if (item is JSONArray) collect(item)
            }
        }
        when (val eps = json.opt("episodes")) {
            is JSONObject -> eps.keys().forEach { k -> eps.optJSONArray(k)?.let { collect(it) } }
            is JSONArray -> collect(eps)
        }
        val out = ArrayList<EpisodeSource>(objects.size)
        objects.forEachIndexed { i, o ->
            val id = o.optString("id").toIntOrNull() ?: return@forEachIndexed
            val title = o.optString("title")
            val info = o.optJSONObject("info")
            val height = info?.optJSONObject("video")?.optInt("height", 0)?.takeIf { it > 0 }
            val duration = info?.optInt("duration_secs", 0)?.takeIf { it > 0 }
            val (season, episode) = SeriesGrouper.seasonEpisode(o.optInt("season", 0), o.optInt("episode_num", 0), title)
            val ext = o.optString("container_extension", "").ifBlank { "mp4" }
            out += EpisodeSource(id, ext, title, season, episode, height, duration, seriesId * 10_000 + i)
        }
        return out
    }

    private fun rawMeta(o: JSONObject): RawMeta = rawMeta { key ->
        when (val v = o.opt(key)) {
            null, JSONObject.NULL -> null
            is JSONArray -> (0 until v.length()).map { v.optString(it) }
            else -> v.toString()
        }
    }

    /** [get] gives a value as text, a list of text, or null. */
    private fun rawMeta(get: (String) -> Any?): RawMeta {
        fun str(vararg keys: String): String? = keys.asSequence()
            .map { (get(it) as? String)?.trim().orEmpty() }
            .firstOrNull { it.isNotEmpty() && it != "null" && it != "0" }
        fun url(key: String): String? = when (val v = get(key)) {
            is List<*> -> v.firstOrNull { (it as? String)?.startsWith("http") == true } as String?
            is String -> v.takeIf { it.startsWith("http") }
            else -> null
        }
        val rating = str("rating")?.replace(',', '.')?.toDoubleOrNull()?.takeIf { it > 0 && it <= 10 }
        val date = str("releaseDate", "release_date", "releasedate", "year")
        val year = date?.let { Regex("(19|20)\\d{2}").find(it)?.value }
        val added = str("added", "last_modified")?.toLongOrNull() ?: 0L
        return RawMeta(
            plot = str("plot", "description"),
            genre = str("genre"),
            backdrop = url("backdrop_path"),
            rating = rating,
            year = year,
            added = added,
            ext = str("container_extension"),
            director = str("director"),
            cast = str("cast", "actors"),
            duration = str("duration", "episode_run_time"),
            tmdb = str("tmdb_id", "tmdb"),
            age = str("age", "mpaa_rating"),
        )
    }

    fun episodeUrl(id: Int, ext: String): String = "$server/series/$username/$password/$id.$ext"

    fun streamUrl(streamId: Int, hls: Boolean): String =
        "$server/live/$username/$password/$streamId." + if (hls) "m3u8" else "ts"
}

/** One programme in the TV guide. */
data class Programme(val title: String, val description: String?, val start: Long, val end: Long)

/** Holds the grouped channel list in memory while the app is open. */
object Library {
    @Volatile
    var data: GroupedLibrary? = null
        private set
    private val byKey = HashMap<String, ChannelGroup>()

    @Synchronized
    fun channel(key: String): ChannelGroup? = byKey[key]

    /** Channels in categories you haven't hidden (Settings → Live TV categories). Favourites always show. */
    fun visible(prefs: Prefs): List<ChannelGroup> {
        val lib = data ?: return emptyList()
        val hidden = prefs.hiddenLiveCategories
        if (hidden.isEmpty()) return lib.channels
        val favs = prefs.favourites
        return lib.channels.filter { ch -> ch.key in favs || ch.categoryKeys.isEmpty() || ch.categoryKeys.any { it !in hidden } }
    }

    @Synchronized
    fun clear() {
        byKey.clear()
        data = null
    }

    private val loadLock = Any()

    /** One load at a time: a second caller waits for the first and gets its result. */
    @Volatile
    var loadedAt = 0L
        private set

    /** [force] fetches a fresh list (event channels are renamed through the day). */
    fun load(api: XtreamApi, force: Boolean = false): GroupedLibrary = synchronized(loadLock) { loadLocked(api, force) }

    private fun loadLocked(api: XtreamApi, force: Boolean): GroupedLibrary {
        if (!force) data?.let { return it }
        // The saved list opens instantly; refreshInBackground() brings it up to date afterwards.
        if (!force) ChannelCache.read()?.let { cached ->
            adopt(cached, ChannelCache.savedAt)
            return cached
        }
        if (force) api.forgetLiveList()
        val cats = api.categories()
        val streams = api.streams()
        if (streams.isEmpty()) throw ApiException("Your account has no live channels")
        val lib = ChannelGrouper.group(cats, streams)
        adopt(lib, System.currentTimeMillis())
        ChannelCache.write(lib)
        return lib
    }

    @Synchronized
    private fun adopt(lib: GroupedLibrary, at: Long) {
        byKey.clear()
        lib.channels.forEach { byKey[it.key] = it }
        data = lib
        loadedAt = at
    }

    @Volatile
    private var refreshedThisRun = false

    /**
     * Downloads a fresh list (once per app run, or when [always]) and returns it only if anything
     * you'd see changed; null if nothing changed or it couldn't be fetched. Blocks.
     */
    fun refreshInBackground(api: XtreamApi, always: Boolean = false): GroupedLibrary? {
        if (refreshedThisRun && !always) return null
        refreshedThisRun = true
        val before = data?.let { ChannelCache.fingerprint(it) }
        val fresh = runCatching { load(api, force = true) }.getOrNull() ?: return null
        return fresh.takeIf { before == null || ChannelCache.fingerprint(it) != before }
    }
}

/** TV shows, loaded the first time the TV Shows tab is opened. */
object Shows {
    @Volatile
    var data: ShowLibrary? = null
        private set
    private val byKey = HashMap<String, Show>()
    private val episodeCache = HashMap<String, List<Episode>>()

    /** The episode list the player is working through (for "next episode"). */
    var queueShow: Show? = null
    var queue: List<Episode> = emptyList()

    @Synchronized
    fun show(key: String): Show? = byKey[key]

    @Synchronized
    fun clear() {
        byKey.clear()
        episodeCache.clear()
        data = null
        queueShow = null
        queue = emptyList()
    }

    /** Movies played through the episode player are queued as a one-episode "show". */
    @Volatile
    var queueIsMovie = false
    var queueTitleKey: String? = null

    fun load(api: XtreamApi): ShowLibrary {
        val lib = SeriesGrouper.group(api.seriesCategories(), api.series())
        adopt(lib)
        return lib
    }

    @Synchronized
    fun adopt(lib: ShowLibrary) {
        byKey.clear()
        episodeCache.clear()
        lib.shows.forEach { byKey[it.key] = it }
        data = lib
    }

    /** Episodes of a show, with every duplicate copy merged into one episode. */
    fun episodes(api: XtreamApi, show: Show): List<Episode> {
        synchronized(this) { episodeCache[show.key]?.let { return it } }
        val all = ArrayList<EpisodeSource>()
        var firstError: Throwable? = null
        var anyOk = false
        for (id in show.seriesIds) {
            try {
                all += api.seriesEpisodes(id)
                anyOk = true
            } catch (e: Exception) {
                if (firstError == null) firstError = e
            }
        }
        if (!anyOk && firstError != null) throw firstError
        val merged = SeriesGrouper.mergeEpisodes(all, show.name)
        synchronized(this) { episodeCache[show.key] = merged }
        return merged
    }
}
