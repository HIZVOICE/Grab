package com.hizvoice.grab

/**
 * V1.7 segment ranges + work-stealing (Pelican Down mechanic).
 *
 * A part is a list of byte ranges covering [0,total) exactly.
 * Each range tracks pos = next byte to fetch. Workers claim a
 * range; when a worker finishes and no unclaimed range is left,
 * it STEALS: the range with the most bytes remaining is split
 * at the midpoint of its remainder — the victim keeps
 * [start,split), the thief takes [split,end). The victim checks
 * its (possibly shrunk) end before every write and truncates an
 * in-flight read at that end, so two workers never write the
 * same byte and the counter never double-counts.
 *
 * Pure logic, no Android: unit-tested directly.
 */
class SegRange(
    val start: Long,
    @Volatile var end: Long,      // exclusive; shrinks when stolen from
    @Volatile var pos: Long = start,
    @Volatile var claimed: Boolean = false
) {
    val remaining: Long get() = (end - pos).coerceAtLeast(0)
    val doneBytes: Long get() = (pos - start).coerceAtLeast(0)
    val isDone: Boolean get() = pos >= end
}

object RangePlanner {
    /** Don't split a remainder smaller than this: the extra
     *  connection would finish before it helps. */
    const val MIN_STEAL_BYTES: Long = 1024L * 1024
    /** Smallest initial segment; caps segment count on
     *  medium files. */
    const val MIN_SEGMENT_BYTES: Long = 1024L * 1024

    /**
     * Adaptive segment count: small files stay single/few
     * (connection setup would cost more than it saves), big
     * files get up to [maxSegments]. Extractor streams pass
     * maxSegments=4 (the proven V1.5/V1.6 count on signed
     * CDN URLs); direct HTTP passes 8.
     */
    fun segmentCount(total: Long, maxSegments: Int, ranges: Boolean = true): Int {
        if (!ranges || total <= 0 || maxSegments <= 1) return 1
        val bySize = (total / MIN_SEGMENT_BYTES).toInt()
        return bySize.coerceIn(1, maxSegments)
    }

    /** Equal initial ranges covering [0,total). */
    fun initial(total: Long, count: Int): MutableList<SegRange> {
        require(total > 0 && count >= 1)
        val n = count.coerceAtMost(maxOf(1, (total / 1).toInt().coerceAtLeast(1)))
        return (0 until n).map { i ->
            val s = total * i / n
            val e = if (i == n - 1) total else total * (i + 1) / n
            SegRange(s, e, s)
        }.toMutableList()
    }

    /**
     * Migrate a V1.6 (or older) partial: equal segments, each
     * with [segments] bytes done. Returns ranges preserving
     * every fetched byte, or null if the saved state cannot be
     * trusted against [total] (caller restarts cleanly —
     * never guesses, never corrupts).
     */
    fun migrate(total: Long, segmentCount: Int, segments: LongArray): MutableList<SegRange>? {
        if (total <= 0 || segmentCount < 1 || segments.size != segmentCount) return null
        val ranges = initial(total, segmentCount)
        for (i in ranges.indices) {
            val done = segments[i]
            if (done < 0 || done > ranges[i].end - ranges[i].start) return null
            ranges[i].pos = ranges[i].start + done
        }
        return if (validate(ranges, total)) ranges else null
    }

    /** Ranges must cover [0,total) contiguously, in order,
     *  with pos inside each range. Anything else is refused. */
    fun validate(ranges: List<SegRange>, total: Long): Boolean {
        if (ranges.isEmpty() || total <= 0) return false
        var expect = 0L
        for (r in ranges) {
            if (r.start != expect || r.end <= r.start || r.end > total) return false
            if (r.pos < r.start || r.pos > r.end) return false
            expect = r.end
        }
        return expect == total
    }

    fun downloaded(ranges: List<SegRange>): Long = ranges.sumOf { it.doneBytes }
    fun isComplete(ranges: List<SegRange>): Boolean = ranges.all { it.isDone }

    /**
     * Claim work for an idle worker: first unclaimed unfinished
     * range, else steal half the largest remainder. Caller must
     * hold the range lock. Returned range is marked claimed.
     * Null = nothing left worth doing (all done, or remainders
     * too small to split — their owners finish them).
     */
    fun claimOrSteal(ranges: MutableList<SegRange>): SegRange? {
        for (r in ranges) if (!r.claimed && !r.isDone) {
            r.claimed = true; return r
        }
        val victim = ranges.filter { it.remaining >= 2 * MIN_STEAL_BYTES }
            .maxByOrNull { it.remaining } ?: return null
        val split = victim.pos + victim.remaining / 2
        if (split <= victim.pos || split >= victim.end) return null
        val stolen = SegRange(split, victim.end, split, claimed = true)
        victim.end = split
        // Keep list sorted by start: insert after the victim.
        ranges.add(ranges.indexOf(victim) + 1, stolen)
        return stolen
    }

    /** Flat [start,end,pos, start,end,pos, ...] for persistence. */
    fun encode(ranges: List<SegRange>): LongArray {
        val out = LongArray(ranges.size * 3)
        ranges.forEachIndexed { i, r ->
            out[i * 3] = r.start; out[i * 3 + 1] = r.end; out[i * 3 + 2] = r.pos
        }
        return out
    }

    /** Inverse of [encode]; null on malformed/invalid state. */
    fun decode(flat: LongArray, total: Long): MutableList<SegRange>? {
        if (flat.isEmpty() || flat.size % 3 != 0) return null
        val ranges = mutableListOf<SegRange>()
        var i = 0
        while (i < flat.size) {
            ranges += SegRange(flat[i], flat[i + 1], flat[i + 2])
            i += 3
        }
        return if (validate(ranges, total)) ranges else null
    }
}
