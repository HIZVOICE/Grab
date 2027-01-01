package com.hizvoice.grab

/**
 * V1.6 speed limit + daily data limit (Pelican Down idea, Grab
 * implementation). Pure logic, no Android imports, so unit tests
 * cover the accounting exactly.
 *
 * One global limiter is shared by every download surface — HTTP
 * segments (primary + companion audio), torrent peer blocks and
 * extractor streams (which download through the same HTTP segment
 * path) — so the cap is the TOTAL speed across all tasks, not
 * per-task. Defaults are Off/Off: existing behaviour unchanged.
 */
object LimitOptions {
    // bytes/second; 0 = Off
    val speedBps: List<Long> = listOf(
        0L, 100L * 1024, 250L * 1024, 500L * 1024,
        1024L * 1024, 2L * 1024 * 1024)
    val speedLabels: List<String> =
        listOf("Off", "100 KB/s", "250 KB/s", "500 KB/s", "1 MB/s", "2 MB/s")

    // bytes/day; 0 = Off
    val dailyBytes: List<Long> = listOf(
        0L, 100L * 1024 * 1024, 250L * 1024 * 1024, 500L * 1024 * 1024,
        1024L * 1024 * 1024, 2L * 1024 * 1024 * 1024)
    val dailyLabels: List<String> =
        listOf("Off", "100 MB", "250 MB", "500 MB", "1 GB", "2 GB")

    fun speedLabel(bps: Long): String =
        speedLabels.getOrElse(speedBps.indexOf(bps)) { "Off" }

    fun dailyLabel(bytes: Long): String =
        dailyLabels.getOrElse(dailyBytes.indexOf(bytes)) { "Off" }
}

/**
 * Virtual-schedule rate limiter. [reserve] books [bytes] against
 * the cap and returns how long the caller must wait before those
 * bytes may flow; concurrent segment/peer threads share one
 * schedule, so their aggregate stays at the cap. The limit is
 * read on every reserve, so a Settings change applies live to
 * downloads already running. [clock] is injectable for tests.
 */
class RateLimiter(private val clock: () -> Long = { System.currentTimeMillis() }) {
    @Volatile var limitBps: Long = 0L
    private var nextFreeMs: Long = 0L

    /** Milliseconds to wait for [bytes]; 0 when Off. */
    @Synchronized
    fun reserve(bytes: Long): Long {
        val limit = limitBps
        if (limit <= 0L || bytes <= 0L) return 0L
        val now = clock()
        val start = maxOf(now, nextFreeMs)
        // ceil so a small read never books zero time at a low cap
        val costMs = (bytes * 1000L + limit - 1L) / limit
        nextFreeMs = start + costMs
        return start - now
    }

    /** Forget the schedule (limit changed): the new cap starts
     *  from now instead of inheriting a long booked wait. */
    @Synchronized
    fun reset() { nextFreeMs = 0L }
}

/**
 * Bytes downloaded today, resetting at local midnight. The day is
 * an opaque key (yyyyMMdd local) supplied by the caller so tests
 * can drive rollover without a clock. Manual Resume after the
 * limit pauses everything sets an override for that day only;
 * the next day starts clean with the limit armed again.
 */
class DailyCounter {
    @Volatile var limitBytes: Long = 0L
    @Volatile var usedBytes: Long = 0L
    @Volatile var dayKey: String = ""
    @Volatile var overrideDayKey: String = ""

    /** Roll to [today] if the day changed. Returns true on rollover. */
    @Synchronized
    fun rollover(today: String): Boolean {
        if (dayKey == today) return false
        dayKey = today
        usedBytes = 0L
        if (overrideDayKey != today) overrideDayKey = ""
        return true
    }

    /** True when today's usage hit the cap and no override is set. */
    @Synchronized
    fun isReached(today: String): Boolean {
        rollover(today)
        return limitBytes > 0L && usedBytes >= limitBytes &&
            overrideDayKey != today
    }

    /**
     * Add downloaded bytes. Returns true only on the add that
     * crosses the cap (the moment everything must pause), so the
     * caller fires the pause + notification exactly once.
     */
    @Synchronized
    fun add(bytes: Long, today: String): Boolean {
        rollover(today)
        val wasReached = limitBytes > 0L && usedBytes >= limitBytes &&
            overrideDayKey != today
        if (bytes > 0L) usedBytes += bytes
        val nowReached = limitBytes > 0L && usedBytes >= limitBytes &&
            overrideDayKey != today
        return nowReached && !wasReached
    }

    /** Manual Resume after a daily pause: ignore the cap today. */
    @Synchronized
    fun overrideToday(today: String) {
        rollover(today)
        overrideDayKey = today
    }
}
