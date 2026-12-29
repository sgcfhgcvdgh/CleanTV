package com.cleantv.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuideModelTest {
    private val min = 60_000L
    private val base = GuideModel.HALF_HOUR * 1000
    private val now = base + 10 * min
    private fun p(name: String, from: Int, to: Int) = Programme(name, null, base + from * min, base + to * min)

    @Test
    fun fillsGapsAndTrimsOverlaps() {
        val c = GuideModel.cells(listOf(p("A", -20, 20), p("B", 15, 40), p("C", 60, 90)), now)
        assertEquals(listOf("A", "B", null, "C", null), c.map { it.programme?.title })
        assertEquals(base, c.first().start)
        c.zipWithNext().forEach { (a, b) -> assertEquals(a.end, b.start) }
    }

    @Test
    fun movesAlongProgrammesAndStopsAtTheEnds() {
        val c = GuideModel.cells(listOf(p("A", 0, 30), p("B", 30, 60)), now)
        assertNull(GuideModel.before(c, now, now))
        val b = GuideModel.after(c, now)!!
        assertEquals("B", b.programme?.title)
        assertNull(GuideModel.after(c, b.start))
        assertEquals("A", GuideModel.before(c, b.start, now)?.programme?.title)
    }

    @Test
    fun emptyGuideIsOneBlock() {
        val c = GuideModel.cells(emptyList(), now)
        assertEquals(1, c.size)
        assertNull(GuideModel.after(c, now))
        assertNull(GuideModel.before(c, now, now))
    }

    @Test
    fun windowFollowsTheBlock() {
        val span = 90 * min
        assertEquals(base, GuideModel.windowFor(base + 30 * min, base, span, now))
        assertEquals(base + 60 * min, GuideModel.windowFor(base + 95 * min, base, span, now))
        assertEquals(base, GuideModel.windowFor(base - 60 * min, base + 60 * min, span, now))
    }
}
