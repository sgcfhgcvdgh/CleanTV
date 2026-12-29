package com.cleantv.app

/** One block in the TV guide grid. No [programme] means the provider has nothing for that time. */
data class GuideCell(val start: Long, val end: Long, val programme: Programme?)

/** The sums behind the guide grid (pure Kotlin, unit tested). */
object GuideModel {
    const val HALF_HOUR = 30 * 60_000L
    private const val TAIL = 7 * 24 * 60 * 60_000L

    fun floorHalfHour(t: Long): Long = t - t % HALF_HOUR

    /** Blocks laid end to end from the last half hour, with gaps filled and overlaps trimmed. */
    fun cells(list: List<Programme>, now: Long): List<GuideCell> {
        val from = floorHalfHour(now)
        var t = from
        val out = ArrayList<GuideCell>(list.size + 2)
        for (p in list.sortedBy { it.start }) {
            if (p.end <= t) continue
            // A minute or less between programmes isn't worth a block of its own.
            if (p.start - t > 60_000L) {
                out += GuideCell(t, p.start, null)
                t = p.start
            }
            out += GuideCell(t, p.end, p)
            t = p.end
        }
        out += GuideCell(t, from + TAIL, null)
        return out
    }

    fun indexAt(cells: List<GuideCell>, time: Long): Int =
        cells.indexOfLast { it.start <= time }.coerceAtLeast(0)

    fun at(cells: List<GuideCell>, time: Long): GuideCell? = cells.getOrNull(indexAt(cells, time))

    /** The block after the one at [time], or null at the end of what the provider sent. */
    fun after(cells: List<GuideCell>, time: Long): GuideCell? {
        val i = indexAt(cells, time) + 1
        val next = cells.getOrNull(i) ?: return null
        return next.takeUnless { it.programme == null && i == cells.lastIndex }
    }

    /** The block before the one at [time], or null when that one is already on now. */
    fun before(cells: List<GuideCell>, time: Long, now: Long): GuideCell? {
        val i = indexAt(cells, time)
        if (i == 0 || cells[i].start <= now) return null
        return cells[i - 1]
    }

    /** Where the grid should start so that a block starting at [start] is comfortably in view. */
    fun windowFor(start: Long, window: Long, span: Long, now: Long): Long {
        val base = floorHalfHour(now)
        val target = when {
            start < window -> floorHalfHour(start)
            start > window + span * 2 / 3 -> floorHalfHour(start) - HALF_HOUR
            else -> window
        }
        return maxOf(base, target)
    }
}
