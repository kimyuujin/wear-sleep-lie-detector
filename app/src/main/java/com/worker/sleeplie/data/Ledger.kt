package com.worker.sleeplie.data

import com.worker.sleeplie.detector.RewardEvent
import java.net.URI

/** Pure ledger types and rules (no Android), shared by [RewardStore] and unit tests. */
data class LedgerState(
    val lastRewardNightKey: String? = null,
    val rewardCount: Int = 0,
    val totalKrw: Int = 0,
    val lastAchievedAt: String? = null,
    val testRewardCount: Int = 0,
)

enum class RecordKind {
    /** Newly credited and durably committed: feedback and phone sync may run. */
    NEW,

    /** This night was already credited: nothing changed. */
    DUPLICATE,

    /** The write could not be committed: do not announce a reward. */
    COMMIT_FAILED,
}

data class RecordResult(val kind: RecordKind, val ledger: LedgerState)

object LedgerLogic {
    /**
     * Returns the next ledger and whether it is a new credit. Test-mode events only bump
     * the test counter and never touch the money total or the night key.
     */
    fun apply(cur: LedgerState, event: RewardEvent, amountKrw: Int, achievedAtIso: String): Pair<RecordKind, LedgerState> =
        when {
            event.testMode -> RecordKind.NEW to cur.copy(testRewardCount = cur.testRewardCount + 1)
            cur.lastRewardNightKey == event.nightKey -> RecordKind.DUPLICATE to cur
            else -> RecordKind.NEW to cur.copy(
                lastRewardNightKey = event.nightKey,
                rewardCount = cur.rewardCount + 1,
                totalKrw = cur.totalKrw + amountKrw,
                lastAchievedAt = achievedAtIso,
            )
        }
}

object WebhookUrl {
    /**
     * Returns the trimmed URL when it is an http/https URL with a non-empty host,
     * "" for an empty input (clears the setting), or null when invalid.
     */
    fun normalize(raw: String?): String? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty()) return ""
        return try {
            val uri = URI(s)
            val scheme = uri.scheme?.lowercase()
            if ((scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()) s else null
        } catch (_: Exception) {
            null
        }
    }
}
