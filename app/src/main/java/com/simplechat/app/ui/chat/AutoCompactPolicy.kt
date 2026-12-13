package com.simplechat.app.ui.chat

import com.simplechat.app.data.CompactionSettings

/**
 * Decide against the configured context window and user turns since the last summary.
 * The budget for requesting a summary is a separate concern: it must not move the trigger.
 */
internal object AutoCompactPolicy {
    enum class Reason { NONE, RATIO, COUNT, RATIO_AND_COUNT }

    fun decide(
        windowTokens: Int,
        usedTokens: Int,
        messagesSinceCompaction: Int,
        settings: CompactionSettings = CompactionSettings(),
    ): Reason {
        if (!settings.enabled) return Reason.NONE
        val ratio = windowTokens > 0 && usedTokens.toFloat() / windowTokens >= settings.ratio
        val count = settings.byCount && messagesSinceCompaction >= settings.count
        return when {
            ratio && count -> Reason.RATIO_AND_COUNT
            ratio -> Reason.RATIO
            count -> Reason.COUNT
            else -> Reason.NONE
        }
    }
}
