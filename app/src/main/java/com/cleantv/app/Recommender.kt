package com.cleantv.app

import kotlin.math.max
import kotlin.math.pow

/**
 * Picks titles for you from what you've watched (pure Kotlin, unit tested).
 *
 * Each watched title adds weight to its genres and provider categories. Recent and finished
 * titles count for more (weight halves every 30 days). Every title in the library is then
 * scored against those weights.
 */
object Recommender {

    class Profile(
        val genres: Map<String, Double>,
        val categories: Map<String, Double>,
        val watched: Set<String>,
        val movieShare: Double,
    ) {
        val isEmpty: Boolean get() = watched.isEmpty()
    }

    private const val HALF_LIFE_DAYS = 30.0

    fun genreKey(g: String): String = g.lowercase().filter { it.isLetter() }
        .replace("scifi", "sciencefiction").replace("sciencefictionfantasy", "sciencefiction")

    fun profile(history: List<Watched>, now: Long = System.currentTimeMillis()): Profile {
        val genres = HashMap<String, Double>()
        val cats = HashMap<String, Double>()
        var movies = 0.0
        var total = 0.0
        for (w in history) {
            val ageDays = max(0L, now - w.time) / 86_400_000.0
            val recency = 0.5.pow(ageDays / HALF_LIFE_DAYS)
            // Watching most of something says more than a 2-minute sample.
            val engagement = if (w.durationMs > 0) 0.4 + 0.6 * w.fraction else 0.7
            val weight = recency * engagement
            // (No Map.merge: it needs Android 7 and the oldest Fire TV Sticks run Android 5.1.)
            for (g in w.genres) genreKey(g).let { genres[it] = (genres[it] ?: 0.0) + weight }
            for (c in w.categoryKeys) cats[c] = (cats[c] ?: 0.0) + weight
            if (w.kind == Kind.MOVIE) movies += weight
            total += weight
        }
        return Profile(genres, cats, history.map { it.key }.toSet(), if (total > 0) movies / total else 0.5)
    }

    /** How much a title shares the genres and categories you watch (0 = nothing in common). */
    fun affinity(p: Profile, t: Title): Double {
        if (p.isEmpty) return 0.0
        val gTotal = p.genres.values.sum().takeIf { it > 0 } ?: 1.0
        val cTotal = p.categories.values.sum().takeIf { it > 0 } ?: 1.0
        val g = t.genres.sumOf { p.genres[genreKey(it)] ?: 0.0 } / gTotal
        val c = t.categoryKeys.sumOf { p.categories[it] ?: 0.0 } / cTotal
        return g * 1.0 + c * 0.6
    }

    fun score(p: Profile, t: Title): Double {
        val a = affinity(p, t)
        if (a <= 0.0) return 0.0
        val kind = if (t.kind == Kind.MOVIE) p.movieShare else 1 - p.movieShare
        val rating = ((t.rating ?: 6.0) - 6.0) / 4.0
        return a + kind * 0.25 + rating * 0.15
    }

    /** Netflix-style "% match", 55-99, relative to the best pick. */
    fun matchPercent(score: Double, best: Double): Int =
        if (best <= 0 || score <= 0) 0 else (55 + 44 * (score / best)).toInt().coerceIn(55, 99)

    /** Highest-scoring titles you haven't watched. */
    fun topPicks(p: Profile, titles: List<Title>, n: Int = 30): List<Pair<Title, Double>> {
        if (p.isEmpty) return emptyList()
        return titles.asSequence()
            .filter { it.key !in p.watched }
            .map { it to score(p, it) }
            .filter { it.second > 0.05 }
            .sortedByDescending { it.second }
            .take(n)
            .toList()
    }

    /** Library-wide counts that tell a telling signal from a common one. */
    class Stats(
        /** Titles per category key. */
        val categorySize: Map<String, Int>,
        /** Titles whose name contains each word. */
        val wordCount: Map<String, Int>,
        val total: Int,
        /** Each title's name words, worked out once. */
        val words: Map<String, List<String>> = emptyMap(),
    ) {
        fun wordsOf(t: Title): List<String> = words[t.key] ?: titleWords(t.name)

        companion object {
            val EMPTY = Stats(emptyMap(), emptyMap(), 0)

            fun of(titles: List<Title>): Stats {
                val cats = HashMap<String, Int>()
                val counts = HashMap<String, Int>()
                val words = HashMap<String, List<String>>(titles.size * 2)
                for (t in titles) {
                    for (c in t.categoryKeys) cats[c] = (cats[c] ?: 0) + 1
                    val w = titleWords(t.name)
                    words[t.key] = w
                    for (x in w) counts[x] = (counts[x] ?: 0) + 1
                }
                return Stats(cats, counts, titles.size, words)
            }
        }
    }

    private val STOP = setOf(
        "the", "and", "with", "from", "that", "this", "part", "movie", "film", "series", "season", "edition",
        "version", "collection", "extended", "directors", "cut", "remastered", "uncut", "special",
    )

    /** The words of a title worth comparing: 4+ letters, not filler, not numbers. */
    fun titleWords(name: String): List<String> =
        name.lowercase().split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 4 && it !in STOP && !it.all { c -> c.isDigit() } }
            .distinct()

    /**
     * Titles like [seed], specific to it:
     *  - the same franchise (an uncommon word shared in the title: "Potter", "Bourne")
     *  - shared genres, when known
     *  - a shared category, counted by how specific it is (a niche category says a lot,
     *    a catch-all "Movies 2024" almost nothing)
     *  - a similar release year
     * plus a small tie-break of its own per title, so two films never get the same list.
     */
    fun similar(
        seed: Title, titles: List<Title>, exclude: Set<String>, n: Int = 20,
        stats: Stats = Stats.EMPTY, extraGenres: List<String> = emptyList(),
    ): List<Title> {
        val total = maxOf(stats.total, titles.size, 2)
        val rare = maxOf(3, (total * 0.002).toInt())
        val sg = (seed.genres + extraGenres).map { genreKey(it) }.toSet()
        val seedWords = stats.wordsOf(seed).filter { (stats.wordCount[it] ?: 1) <= rare }.toSet()
        val seedYear = seed.year?.toIntOrNull()
        val logTotal = kotlin.math.ln(total.toDouble())

        fun specificity(cat: String): Double {
            val size = stats.categorySize[cat] ?: return 0.4
            if (size >= total) return 0.0
            return (kotlin.math.ln(total.toDouble() / size) / logTotal).coerceIn(0.0, 1.0)
        }

        fun score(t: Title): Double {
            var sc = 0.0
            if (sg.isNotEmpty() && t.genres.isNotEmpty()) {
                val tg = t.genres.map { genreKey(it) }.toSet()
                sc += (sg intersect tg).size.toDouble() / (sg + tg).size
            }
            val shared = t.categoryKeys.filter { it in seed.categoryKeys }
            if (shared.isNotEmpty()) sc += 0.7 * shared.maxOf { specificity(it) }
            if (seedWords.isNotEmpty()) {
                val same = stats.wordsOf(t).count { it in seedWords }
                if (same > 0) sc += if (same >= 2) 0.95 else 0.8
            }
            val ty = t.year?.toIntOrNull()
            if (seedYear != null && ty != null) sc += 0.25 * kotlin.math.exp(-kotlin.math.abs(ty - seedYear) / 5.0)
            if (t.kind == seed.kind) sc += 0.05
            sc += ((t.rating ?: 6.0) - 6.0) / 40.0
            // A tie-break of this pair's own, so lists differ from title to title.
            sc += ((seed.key + "|" + t.key).hashCode() and 0xffff) / 65535.0 * 0.06
            return sc
        }

        val scored = titles.asSequence()
            .filter { it.key != seed.key && it.key !in exclude }
            .map { it to score(it) }
            .toList()
        val strong = scored.filter { it.second > 0.32 }
        // Little to go on: take the best of what there is rather than nothing.
        val pick = if (strong.size >= 4) strong else scored.filter { it.second > 0.15 }
        return pick.sortedByDescending { it.second }.take(n).map { it.first }
    }
}
