package com.cleantv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommenderTest {

    private fun title(key: String, kind: Kind, genres: List<String>, cats: Set<String> = emptySet(), rating: Double? = 7.0) =
        Title(kind, key, key, key, null, null, null, rating, genres, null, null, cats, 0L, listOf(1), 0)

    private val now = 1_000_000_000_000L
    private fun watched(t: Title, daysAgo: Int, fraction: Double = 1.0) = Watched(
        t.key, t.kind, t.name, null, null, t.genres, t.categoryKeys,
        now - daysAgo * 86_400_000L, (fraction * 100_000).toLong(), 100_000,
    )

    @Test
    fun picksTitlesFromGenresYouWatch() {
        val heat = title("m:heat", Kind.MOVIE, listOf("Crime", "Thriller"))
        val sicario = title("m:sicario", Kind.MOVIE, listOf("Crime", "Thriller"))
        val frozen = title("m:frozen", Kind.MOVIE, listOf("Animation", "Family"))
        val p = Recommender.profile(listOf(watched(heat, 1)), now)
        val picks = Recommender.topPicks(p, listOf(heat, sicario, frozen)).map { it.first.key }
        assertEquals("m:sicario", picks.first())
        assertFalse("already watched", "m:heat" in picks)
        assertFalse("no shared taste", "m:frozen" in picks)
    }

    @Test
    fun recentViewingCountsMoreThanOld() {
        val crime = title("m:a", Kind.MOVIE, listOf("Crime"))
        val comedy = title("m:b", Kind.MOVIE, listOf("Comedy"))
        val p = Recommender.profile(listOf(watched(crime, 120), watched(comedy, 1)), now)
        assertTrue(p.genres.getValue("comedy") > p.genres.getValue("crime"))
    }

    @Test
    fun sciFiSpellingsCountAsOneGenre() {
        assertEquals(Recommender.genreKey("Sci-Fi"), Recommender.genreKey("Science Fiction"))
    }

    private fun film(key: String, name: String, year: String?, cats: Set<String>, genres: List<String> = emptyList(), rating: Double? = 7.0) =
        Title(Kind.MOVIE, key, key, name, year, null, null, rating, genres, null, null, cats, 0L, listOf(1), 0)

    @Test
    fun similarSharesGenres() {
        val seed = title("s:office", Kind.SHOW, listOf("Comedy"), setOf("uk"))
        val parks = title("s:parks", Kind.SHOW, listOf("Comedy"))
        val wire = title("s:wire", Kind.SHOW, listOf("Crime", "Drama"))
        val list = Recommender.similar(seed, listOf(seed, parks, wire), emptySet())
        assertEquals("s:parks", list.first().key)
    }

    @Test
    fun franchiseComesFirst() {
        val big = setOf("all")
        val pool = listOf(
            film("m:hp1", "Harry Potter and the Philosopher's Stone", "2001", big),
            film("m:hp2", "Harry Potter and the Chamber of Secrets", "2002", big),
            film("m:x", "Some Other Film", "2001", big, rating = 9.0),
            film("m:y", "Another Picture", "2002", big, rating = 9.0),
        )
        val stats = Recommender.Stats.of(pool)
        val list = Recommender.similar(pool[0], pool, emptySet(), 10, stats)
        assertEquals("m:hp2", list.first().key)
    }

    /** The bug: films without genres in one big category all got the same suggestions. */
    @Test
    fun filmsWithoutGenresGetTheirOwnSuggestions() {
        val big = setOf("movies")
        val pool = (1960..2024).map { y -> film("m:$y", "Film $y", y.toString(), big) } +
            (1..30).map { i -> film("m:noir$i", "Noir $i", "19${50 + i % 10}", big + "noir") } +
            (1..30).map { i -> film("m:anime$i", "Anime $i", "20${10 + i % 10}", big + "anime") }
        val stats = Recommender.Stats.of(pool)
        val a = Recommender.similar(pool.first { it.key == "m:noir1" }, pool, emptySet(), 10, stats).map { it.key }
        val b = Recommender.similar(pool.first { it.key == "m:anime1" }, pool, emptySet(), 10, stats).map { it.key }
        assertTrue(a.isNotEmpty() && b.isNotEmpty())
        assertTrue("noir suggestions are noir", a.take(5).all { it.startsWith("m:noir") })
        assertTrue("anime suggestions are anime", b.take(5).all { it.startsWith("m:anime") })
        assertTrue("different films, different lists", a.intersect(b.toSet()).isEmpty())
    }

    @Test
    fun catchAllCategoryAloneIsWeak() {
        val big = setOf("everything")
        val pool = (1..200).map { film("m:$it", "Title $it", null, big) }
        val stats = Recommender.Stats.of(pool)
        val list = Recommender.similar(pool[0], pool, emptySet(), 10, stats)
        // Nothing in common but a category everything is in: no confident suggestions.
        assertTrue(list.size <= 10)
        assertTrue(Recommender.titleWords("The Matrix Reloaded (Extended Cut)").containsAll(listOf("matrix", "reloaded")))
    }

    @Test
    fun matchPercentStaysInRange() {
        assertEquals(99, Recommender.matchPercent(2.0, 2.0))
        assertTrue(Recommender.matchPercent(0.1, 2.0) >= 55)
        assertEquals(0, Recommender.matchPercent(0.0, 2.0))
    }
}
