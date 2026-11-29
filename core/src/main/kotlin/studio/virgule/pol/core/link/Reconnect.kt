package studio.virgule.pol.core.link

/**
 * When to look for the paired gateway again, shared by the Android client (and mirrored on iOS).
 *
 * - Exponential backoff with a cap, so a gateway that is away costs little battery, and a little jitter so two
 *   clients don't retry in lock-step.
 * - [reset] after a session really carried data, so the next drop reconnects quickly again.
 * - A scan-start budget: Android allows an app about 5 scan starts in 30 s and then *silently* returns no results
 *   ("app scanning too frequently") for the rest of the window, which looks exactly like "searching for ever".
 *   [nextScanDelayMs] waits out the window instead.
 *
 * Pure logic with an injected clock, so it is unit-tested without Bluetooth.
 */
class ReconnectPolicy(
    private val now: () -> Long,
    private val delaysMs: LongArray = longArrayOf(1_000, 2_000, 5_000, 10_000, 30_000),
    private val jitter: (Long) -> Long = { maxMs -> if (maxMs <= 0) 0 else (Math.random() * maxMs).toLong() },
    private val maxScanStarts: Int = 5,
    private val scanWindowMs: Long = 30_000,
) {
    var failures = 0
        private set
    private val scanStarts = ArrayDeque<Long>()

    /** Delay before the next attempt after a failure; each call counts one more failure. */
    fun nextRetryDelayMs(): Long {
        val base = delaysMs[failures.coerceAtMost(delaysMs.size - 1)]
        failures++
        return base + jitter(base / 10)
    }

    /** Low-power scanning once the gateway has been away for a while. */
    val lowPower: Boolean get() = failures > 3

    /** A session came up and data flowed: start over with short delays. */
    fun reset() { failures = 0 }

    /** How long to wait before a scan may start without hitting the platform's scan-start limit (0 = now). */
    fun nextScanDelayMs(): Long {
        val t = now()
        while (scanStarts.isNotEmpty() && t - scanStarts.first() >= scanWindowMs) scanStarts.removeFirst()
        if (scanStarts.size < maxScanStarts) return 0
        return (scanStarts.first() + scanWindowMs - t).coerceAtLeast(1)
    }

    /** Call when a scan actually started. */
    fun onScanStarted() { scanStarts.addLast(now()) }
}
