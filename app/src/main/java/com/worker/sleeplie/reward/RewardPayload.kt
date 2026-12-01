package com.worker.sleeplie.reward

import com.worker.sleeplie.detector.RewardEvent
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** JSON body shared by the webhook POST and the Wearable message. Pure Kotlin. */
data class RewardPayload(
    val nightKey: String,
    val achievedAt: String,
    val amountKrw: Int,
    val totalKrw: Int,
    val test: Boolean,
) {
    fun toJson(): String = buildString {
        append('{')
        append("\"event\":").append(quote(EVENT)).append(',')
        append("\"nightKey\":").append(quote(nightKey)).append(',')
        append("\"achievedAt\":").append(quote(achievedAt)).append(',')
        append("\"amountKrw\":").append(amountKrw).append(',')
        append("\"totalKrw\":").append(totalKrw).append(',')
        append("\"test\":").append(test)
        append('}')
    }

    companion object {
        const val EVENT = "sleep_lie_reward"
        const val MESSAGE_PATH = "/sleep_lie_reward"

        fun from(event: RewardEvent, amountKrw: Int, totalKrw: Int, zone: ZoneId): RewardPayload =
            RewardPayload(
                nightKey = event.nightKey,
                achievedAt = event.achievedAt.atZone(zone).withNano(0)
                    .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                amountKrw = amountKrw,
                totalKrw = totalKrw,
                test = event.testMode,
            )

        private fun quote(s: String): String = buildString {
            append('"')
            for (c in s) {
                when {
                    c == '"' -> append("\\\"")
                    c == '\\' -> append("\\\\")
                    c == '\n' -> append("\\n")
                    c == '\r' -> append("\\r")
                    c == '\t' -> append("\\t")
                    c < ' ' -> append(String.format("\\u%04x", c.code))
                    else -> append(c)
                }
            }
            append('"')
        }
    }
}
