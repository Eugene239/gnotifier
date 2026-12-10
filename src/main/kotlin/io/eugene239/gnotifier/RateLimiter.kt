package io.eugene239.gnotifier

/** One shared bearer identity, so spoofed IP headers never grant extra capacity. */
internal class RateLimiter(private val limit: Int, private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val events = ArrayDeque<Long>()
    @Synchronized fun allow(): Boolean {
        val time = now()
        while (events.isNotEmpty() && time - events.first() >= 60_000) events.removeFirst()
        if (events.size >= limit) return false
        events.addLast(time)
        return true
    }
}

class TopicPolicyException(val disabled: Boolean = false) : RuntimeException()
class OutboxFullException : RuntimeException()
class IdempotencyConflictException : RuntimeException()
