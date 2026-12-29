package com.cleantv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class CatalogCacheTest {
    private val part = CatalogPart(
        ShowLibrary(
            listOf(MergedCategory("drama", "Drama", 0), MergedCategory("uk", "UK Films", 1)),
            listOf(
                Show("tmdb:12", "Café Noir (2021)", listOf(5, 9), linkedSetOf("uk", "drama"), "http://x/p.jpg", 0),
                Show("|untitled|", "Untitled", listOf(7), emptySet(), null, 1),
            ),
        ),
        listOf(
            Title(
                Kind.MOVIE, "m:tmdb:12", "tmdb:12", "Café Noir", "2021", "http://x/p.jpg", "http://x/b.jpg", 7.4,
                listOf("Drama", "Crime"), "A plot – with “quotes”.", "12", linkedSetOf("uk", "drama"), 1700000000L, listOf(5, 9), 0,
            ),
            Title(
                Kind.MOVIE, "m:|untitled|", "|untitled|", "Untitled", null, null, null, null,
                emptyList(), null, null, emptySet(), 0L, listOf(7), 1,
            ),
        ),
        mapOf(9 to "mkv"),
    )

    private fun bytes() = ByteArrayOutputStream().also { CatalogCache.encode(it, Kind.MOVIE, 42, part) }.toByteArray()

    @Test fun comesBackTheSame() {
        val back = CatalogCache.decode(ByteArrayInputStream(bytes()), Kind.MOVIE, 42)!!
        assertEquals(part.titles, back.titles)
        assertEquals(part.lib, back.lib)
        assertEquals(part.ext, back.ext)
        assertTrue(part.sameAs(back))
    }

    @Test fun anotherLoginOrKindIsRefused() {
        assertNull(CatalogCache.decode(ByteArrayInputStream(bytes()), Kind.MOVIE, 43))
        assertNull(CatalogCache.decode(ByteArrayInputStream(bytes()), Kind.SHOW, 42))
    }
}
