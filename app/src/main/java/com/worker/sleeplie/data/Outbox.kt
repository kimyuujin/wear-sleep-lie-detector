package com.worker.sleeplie.data

/** One pending webhook payload with its retry bookkeeping (pure, no Android). */
data class OutboxEntry(
    val id: String,
    val json: String,
    val attempts: Int,
    val createdAtMs: Long,
) {
    /** Stored form: `v2|attempts|createdAtMs|json` (the JSON may contain '|'). */
    fun encode(): String = "$PREFIX$attempts|$createdAtMs|$json"

    companion object {
        private const val PREFIX = "v2|"

        /**
         * Decodes a stored value. A legacy value (bare JSON from the first version) gets
         * 0 attempts and [nowMs] as its creation time; it is rewritten in the new form on
         * its first failed retry. Returns null for an unreadable value.
         */
        fun decode(id: String, raw: String, nowMs: Long): OutboxEntry? {
            if (!raw.startsWith(PREFIX)) return if (raw.isBlank()) null else OutboxEntry(id, raw, 0, nowMs)
            val parts = raw.substring(PREFIX.length).split('|', limit = 3)
            if (parts.size != 3) return null
            val attempts = parts[0].toIntOrNull() ?: return null
            val created = parts[1].toLongOrNull() ?: return null
            return OutboxEntry(id, parts[2], attempts, created)
        }
    }
}

enum class DeliveryVerdict {
    /** 2xx: remove from the outbox. */
    DELIVERED,

    /** Permanent rejection (4xx except 408/429): retrying cannot help, drop it. */
    DROP,

    /** Network error, 408, 429, 5xx or anything else: keep and retry later. */
    RETRY,
}

/**
 * Bounds for the webhook outbox so one bad payload or a dead endpoint cannot block the queue
 * forever: permanent 4xx answers are dropped at once, and every entry has an attempt limit,
 * a maximum age and a place in a capped queue (oldest dropped first).
 */
object OutboxPolicy {
    const val MAX_ATTEMPTS = 10
    const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    const val MAX_ENTRIES = 20

    /** Test-mode rewards are sent once at most and never queued. */
    fun shouldEnqueue(testMode: Boolean, url: String): Boolean = !testMode && url.isNotBlank()

    fun verdict(code: Int?): DeliveryVerdict = when {
        code == null -> DeliveryVerdict.RETRY
        code in 200..299 -> DeliveryVerdict.DELIVERED
        code == 408 || code == 429 -> DeliveryVerdict.RETRY
        code in 400..499 -> DeliveryVerdict.DROP
        else -> DeliveryVerdict.RETRY
    }

    /** The entry after one more failed attempt, or null when it has used up its attempts. */
    fun afterFailure(entry: OutboxEntry): OutboxEntry? =
        entry.copy(attempts = entry.attempts + 1).takeIf { it.attempts < MAX_ATTEMPTS }

    /**
     * Splits [entries] into (kept, oldest first; dropped). Dropped: attempts used up, older
     * than [MAX_AGE_MS], or beyond the newest [MAX_ENTRIES].
     */
    fun prune(entries: List<OutboxEntry>, nowMs: Long): Pair<List<OutboxEntry>, List<OutboxEntry>> {
        val sorted = entries.sortedWith(compareBy<OutboxEntry>({ it.createdAtMs }, { it.id }))
        val (alive, dead) = sorted.partition {
            it.attempts < MAX_ATTEMPTS && nowMs - it.createdAtMs <= MAX_AGE_MS
        }
        val overflow = alive.size - MAX_ENTRIES
        return if (overflow > 0) alive.drop(overflow) to dead + alive.take(overflow) else alive to dead
    }
}
