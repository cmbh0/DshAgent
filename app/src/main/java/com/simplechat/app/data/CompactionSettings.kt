package com.simplechat.app.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Stable section IDs keep overrides meaningful across language changes. Empty fields use the template. */
@Serializable
data class SummarySection(
    val enabled: Boolean = true,
    val title: String = "",
    val instruction: String = "",
)

@Serializable
data class CompactionSettings(
    val presetId: String = "CUSTOM",
    val contextTokens: Int = DefaultWindow,
    val maxWindowTokens: Int = DefaultMaxWindow,
    val maxWindowEnabled: Boolean = false,
    val enabled: Boolean = true,
    val ratio: Float = DefaultRatio,
    val byCount: Boolean = true,
    val count: Int = DefaultCount,
    val rules: String = "",
    val sections: Map<String, SummarySection> = emptyMap(),
    val reviewEnabled: Boolean = true,
    val reviewTitle: String = "",
    val chunked: Boolean = true,
) {
    fun effectiveWindow(base: Int): Int = if (maxWindowEnabled) maxWindowTokens else base

    fun withSection(id: String, change: (SummarySection) -> SummarySection): CompactionSettings {
        val section = change(sections[id] ?: SummarySection())
        return copy(sections = if (section == SummarySection()) sections - id else sections + (id to section))
    }

    fun encode(): String = json.encodeToString(this)

    companion object {
        const val DefaultWindow = 64 * 1024
        const val DefaultMaxWindow = 200 * 1024
        const val DefaultRatio = 0.70f
        const val DefaultCount = 16

        private val json = Json { ignoreUnknownKeys = true }

        fun decode(raw: String?, legacy: CompactionSettings = CompactionSettings()): CompactionSettings {
            val value = raw?.let { runCatching { json.decodeFromString<CompactionSettings>(it) }.getOrNull() }
                ?: legacy
            return value.copy(
                contextTokens = value.contextTokens.coerceIn(4_096, 4_000_000),
                maxWindowTokens = value.maxWindowTokens.coerceIn(4_096, 4_000_000),
                ratio = value.ratio.takeIf { it > 0f && it < 1f } ?: DefaultRatio,
                count = value.count.takeIf { it > 0 } ?: DefaultCount,
            )
        }
    }
}

/** History limits count previous user turns, not the number of attachments. */
data class HistoryRetention(
    val imageTurns: Int = 2,
    val mediaTurns: Int = 1,
)
