package com.simplechat.app.ui.chat

import com.simplechat.app.data.CompactionSettings
import com.simplechat.app.ui.chat.AutoCompactPolicy.Reason
import org.junit.Assert.assertEquals
import org.junit.Test

class AutoCompactPolicyTest {
    @Test
    fun noHiddenMultiplierOrExemptionForAnyWindow() {
        for (window in listOf(4096, 32_768, 65_536, 131_072, 524_288, 1_048_576, 4_000_000)) {
            val threshold = (window * 7 + 9) / 10
            assertEquals(Reason.NONE, AutoCompactPolicy.decide(window, threshold - 1, 15))
            assertEquals(Reason.RATIO, AutoCompactPolicy.decide(window, threshold, 15))
            assertEquals(Reason.COUNT, AutoCompactPolicy.decide(window, 1, 16))
            assertEquals(Reason.RATIO_AND_COUNT, AutoCompactPolicy.decide(window, threshold, 16))
        }
    }

    @Test
    fun countCanTriggerWithUnknownTokenWindow() {
        assertEquals(Reason.NONE, AutoCompactPolicy.decide(0, 1_000_000, 15))
        assertEquals(Reason.COUNT, AutoCompactPolicy.decide(0, 1_000_000, 16))
    }

    @Test
    fun switchesApplyIndependentlyAndNoHardLimitOverridesOptOut() {
        val options = CompactionSettings(ratio = 0.83f, count = 2)
        assertEquals(Reason.NONE, AutoCompactPolicy.decide(100_000, 82_999, 1, options))
        assertEquals(Reason.COUNT, AutoCompactPolicy.decide(100_000, 82_999, 2, options))
        assertEquals(Reason.NONE, AutoCompactPolicy.decide(100_000, 82_999, 2, options.copy(byCount = false)))
        assertEquals(Reason.RATIO, AutoCompactPolicy.decide(100_000, 83_000, 2, options.copy(byCount = false)))
        assertEquals(Reason.NONE, AutoCompactPolicy.decide(100_000, 100_000, 100, options.copy(enabled = false)))
    }

    @Test
    fun settingsRoundTripIncludingOneMessageThresholdAndLanguageIndependentOverrides() {
        val defaults = CompactionSettings()
        assertEquals(64 * 1024, defaults.contextTokens)
        assertEquals(200 * 1024, defaults.maxWindowTokens)
        assertEquals(32_768, defaults.effectiveWindow(32_768))
        assertEquals(200 * 1024, defaults.copy(maxWindowEnabled = true).effectiveWindow(32_768))
        val custom = defaults.copy(
            ratio = .987f, count = 1, rules = "preserve settings", reviewEnabled = false,
            reviewTitle = "Earlier interactions", maxWindowEnabled = true,
        ).withSection("core_task") { it.copy(title = "Work", instruction = "Include a checklist.") }
        assertEquals(custom, CompactionSettings.decode(custom.encode()))
        assertEquals(custom, CompactionSettings.decode(null, legacy = custom))
        assertEquals(custom, CompactionSettings.decode("not JSON", legacy = custom))
        assertEquals(defaults, CompactionSettings.decode("""{"ratio":1.1,"count":-2,"future":true}"""))
        assertEquals(Reason.COUNT, AutoCompactPolicy.decide(1_048_576, 0, 1, custom))
    }
}
