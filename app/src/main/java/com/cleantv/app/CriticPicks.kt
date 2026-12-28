package com.cleantv.app

import android.content.Context
import org.json.JSONArray

/** One title professional critics rate highly (Rotten Tomatoes Tomatometer and/or Metascore). */
data class CriticScore(val tomatometer: Int?, val metascore: Int?) {
    /** One number to sort by: the stronger of the two, on a 0-100 scale. */
    val best: Int get() = maxOf(tomatometer ?: 0, metascore ?: 0)

    /** Short badge for a card: "RT 97%" or "MC 88". */
    val badge: String get() = if ((tomatometer ?: 0) >= (metascore ?: 0)) "RT ${tomatometer}%" else "MC $metascore"

    /** Longer line for the billboard. */
    val line: String
        get() = listOfNotNull(
            tomatometer?.let { "Rotten Tomatoes $it%" },
            metascore?.let { "Metascore $it" },
        ).joinToString("  ·  ")
}

/**
 * Must-watch films and series by critics' scores. The list (from Wikidata, built at each app
 * build) ships inside the app, so it works offline; a newer copy is picked up from the release
 * when available. Matching to your provider's titles is by name and year.
 */
object CriticPicks {
    private const val URL = "https://github.com/sgcfhgcvdgh/CleanTV/releases/download/latest/critics.json"

    private class Entry(val name: String, val year: Int?, val kind: Kind, val score: CriticScore)

    @Volatile private var byTitleKey: Map<String, CriticScore> = emptyMap()
    @Volatile var version = 0; private set
    @Volatile private var builtFor = -1

    /** The critics' score for one of your titles, if it's on the list. */
    fun scoreOf(t: Title): CriticScore? = byTitleKey[t.key]

    /** Your titles critics rate highest, best first. */
    fun picks(kind: Kind, n: Int = 40): List<Pair<Title, CriticScore>> {
        val pool = if (kind == Kind.MOVIE) Catalog.movies else Catalog.shows
        return pool.mapNotNull { t -> byTitleKey[t.key]?.let { t to it } }
            .sortedWith(compareByDescending<Pair<Title, CriticScore>> { it.second.best }.thenByDescending { it.first.rating ?: 0.0 })
            .take(n)
    }

    private fun parse(text: String): List<Entry> {
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return emptyList()
        val out = ArrayList<Entry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val kind = if (o.optString("k") == "s") Kind.SHOW else Kind.MOVIE
            val year = o.optInt("y", 0).takeIf { it > 0 }
            val score = CriticScore(o.optInt("rt", 0).takeIf { it > 0 }, o.optInt("mc", 0).takeIf { it > 0 })
            out += Entry(o.optString("t"), year, kind, score)
            o.optJSONArray("a")?.let { a -> for (j in 0 until a.length()) out += Entry(a.optString(j), year, kind, score) }
        }
        return out
    }

    /**
     * Matches the critics' list to your library (blocks; call from a background thread). Uses the
     * copy inside the app straight away, then a fresher one from the release when there is one.
     */
    fun load(context: Context) {
        if (builtFor == Catalog.index.version) return
        val bundled = runCatching { context.assets.open("critics.json").bufferedReader().use { it.readText() } }.getOrNull()
        val fresh = Net.get(URL, 3 * Net.DAY)
        val entries = parse(fresh ?: bundled ?: return).ifEmpty { bundled?.let { parse(it) } ?: emptyList() }
        if (entries.isEmpty()) return

        // Index your titles by normalised name, then find each critics' title among them.
        val index = HashMap<String, MutableList<Title>>()
        for (t in Catalog.movies + Catalog.shows) index.getOrPut(t.kind.name + Catalog.normalise(t.name)) { ArrayList() } += t
        val out = HashMap<String, CriticScore>()
        for (e in entries) {
            val same = index[e.kind.name + Catalog.normalise(e.name)] ?: continue
            // Same name: the one whose year is closest (within a year), or the only one with no year.
            val match = same.filter { t ->
                val ty = t.year?.toIntOrNull()
                ty == null || e.year == null || kotlin.math.abs(ty - e.year) <= 1
            }.minByOrNull { t ->
                val ty = t.year?.toIntOrNull()
                if (ty == null || e.year == null) 5 else kotlin.math.abs(ty - e.year)
            } ?: continue
            val old = out[match.key]
            if (old == null || e.score.best > old.best) out[match.key] = e.score
        }
        byTitleKey = out
        builtFor = Catalog.index.version
        version++
    }
}
