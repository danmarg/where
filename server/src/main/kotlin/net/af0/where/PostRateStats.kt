package net.af0.where

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Counts accepted posts per routing token and per client IP over a window (an hour in
 * production), so the server can log how often clients send without logging who sends. Each
 * [snapshotAndReset] returns only histograms and totals; the keys never leave this object and are
 * dropped at every reset, in keeping with the spec's rule that request logs carry neither tokens
 * nor client IPs (§2.1.1).
 *
 * Both views are approximate, in opposite directions:
 * - A token is one direction of one friendship, and it rotates on every DH ratchet step (§5.4),
 *   so one sender's posts can spread over several tokens within the window: a lower bound on the
 *   per-friend rate.
 * - An IP is roughly one device, summed over all its friends. Carrier NAT can put several devices
 *   behind one IP (an overcount) and a device that changes network splits across IPs.
 *
 * At the 5-minute heartbeat a stationary device posts 12 times an hour per friend, so a long
 * tail far above that (per IP, allowing for a few friends each) points at clients sending too
 * often.
 */
class PostRateStats(
    private val maxKeys: Int = MAX_KEYS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val perToken = ConcurrentHashMap<String, Int>()
    private val perIp = ConcurrentHashMap<String, Int>()
    private val sessionFrames = AtomicLong()
    private val otherPosts = AtomicLong()
    private val duplicates = AtomicLong()
    private val windowStart = AtomicLong(clock())

    // Posts from keys that arrived after a map was full: counted in the totals, not the histogram.
    private val untrackedTokens = AtomicLong()
    private val untrackedIps = AtomicLong()

    fun record(
        token: String,
        ip: String,
        sessionFrame: Boolean,
    ) {
        (if (sessionFrame) sessionFrames else otherPosts).incrementAndGet()
        if (!bump(perToken, token)) untrackedTokens.incrementAndGet()
        if (!bump(perIp, ip)) untrackedIps.incrementAndGet()
    }

    /** A retry of a msgId the store already has: counted apart, in no histogram. */
    fun recordDuplicate() {
        duplicates.incrementAndGet()
    }

    // The size check isn't atomic with the insert, so a burst can overshoot maxKeys a little;
    // the bound only needs to stop a flood of random tokens from growing the map without limit.
    // The increment runs inside merge, atomically with drain's remove, so no post is lost to a
    // counter the map no longer holds.
    private fun bump(
        map: ConcurrentHashMap<String, Int>,
        key: String,
    ): Boolean {
        if (map.size >= maxKeys && !map.containsKey(key)) return false
        map.merge(key, 1, Int::plus)
        return true
    }

    /** The counts since the last call, then starts a new window. */
    fun snapshotAndReset(): Snapshot {
        val now = clock()
        val tokenCounts = drain(perToken)
        val ipCounts = drain(perIp)
        return Snapshot(
            windowMs = now - windowStart.getAndSet(now),
            sessionFrames = sessionFrames.getAndSet(0),
            otherPosts = otherPosts.getAndSet(0),
            duplicates = duplicates.getAndSet(0),
            tokens = Histogram.of(tokenCounts, untrackedTokens.getAndSet(0)),
            ips = Histogram.of(ipCounts, untrackedIps.getAndSet(0)),
        )
    }

    // Removes each key as it's read, so a post racing the snapshot lands in this window or the next,
    // never neither (bump's merge is atomic with the remove). The totals are separate counters, so
    // at a window edge they can disagree with the histograms by a post or two.
    private fun drain(map: ConcurrentHashMap<String, Int>): List<Int> = map.keys.mapNotNull { key -> map.remove(key) }

    data class Snapshot(
        /** How long the window ran: an hour, or less when the server stopped partway. */
        val windowMs: Long,
        val sessionFrames: Long,
        val otherPosts: Long,
        val duplicates: Long,
        val tokens: Histogram,
        val ips: Histogram,
    ) {
        /** One log line: no token, IP or msgId, only counts. */
        fun format(): String =
            "Post rates over the last ${windowMs / 60_000} min: posts=${sessionFrames + otherPosts} " +
                "(session frames $sessionFrames, other $otherPosts), duplicates=$duplicates; " +
                "per token: ${tokens.format()}; per IP: ${ips.format()}"
    }

    data class Histogram(
        val keys: Int,
        val median: Int,
        val p90: Int,
        val p99: Int,
        val max: Int,
        /** Keys whose count fell in each of [BUCKET_UPPER_BOUNDS]' ranges, the last one open-ended. */
        val buckets: List<Int>,
        val untracked: Long,
    ) {
        fun format(): String {
            val ranges =
                BUCKET_UPPER_BOUNDS.indices.joinToString(" ") { i ->
                    val low = if (i == 0) 1 else BUCKET_UPPER_BOUNDS[i - 1] + 1
                    val high = BUCKET_UPPER_BOUNDS[i]
                    val label =
                        if (high == Int.MAX_VALUE) {
                            "$low+"
                        } else if (low == high) {
                            "$low"
                        } else {
                            "$low-$high"
                        }
                    "$label:${buckets[i]}"
                }
            val overflow = if (untracked > 0) " untracked=$untracked" else ""
            return "n=$keys median=$median p90=$p90 p99=$p99 max=$max [$ranges]$overflow"
        }

        companion object {
            fun of(
                counts: List<Int>,
                untracked: Long,
            ): Histogram {
                val sorted = counts.sorted()

                fun pct(p: Double) = if (sorted.isEmpty()) 0 else sorted[((sorted.size - 1) * p).toInt()]
                val buckets = IntArray(BUCKET_UPPER_BOUNDS.size)
                for (c in sorted) buckets[BUCKET_UPPER_BOUNDS.indexOfFirst { c <= it }]++
                return Histogram(
                    keys = sorted.size,
                    median = pct(0.5),
                    p90 = pct(0.9),
                    p99 = pct(0.99),
                    max = sorted.lastOrNull() ?: 0,
                    buckets = buckets.toList(),
                    untracked = untracked,
                )
            }
        }
    }

    companion object {
        /** How often the server logs and resets these counts. */
        const val WINDOW_MS = 60 * 60 * 1000L

        // Enough for every real token and IP in an hour many times over; see bump().
        const val MAX_KEYS = 100_000

        // Per-hour ranges: 12 is one friend at the 5-minute heartbeat, 120 one every 30 s (the
        // scheduler's floor while moving).
        val BUCKET_UPPER_BOUNDS = listOf(1, 3, 6, 12, 24, 60, 120, 360, Int.MAX_VALUE)
    }
}
