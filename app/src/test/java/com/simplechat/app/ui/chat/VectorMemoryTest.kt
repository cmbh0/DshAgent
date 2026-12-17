package com.simplechat.app.ui.chat

import com.simplechat.app.data.CompactionSettings
import org.junit.Assert.*
import org.junit.Test

class VectorMemoryTest {
    @Test fun restoresBatchOrderAndRanksByAngle() {
        val data = parseVectors("""{"data":[{"index":1,"embedding":[0,8]},{"index":0,"embedding":[1,0]}]}""", 2)
        val q = floatArrayOf(2f, 0f)
        assertEquals(1.0, cosine(q, data[0]), 1e-6)
        assertEquals(0.0, cosine(q, data[1]), 1e-6)
    }

    @Test fun rejectsCorruptOrIncompatibleVectors() {
        assertTrue(runCatching { parseVectors("""{"data":[{"index":1,"embedding":[1]}]}""", 1) }.isFailure)
        assertTrue(runCatching { cosine(floatArrayOf(0f), floatArrayOf(1f)) }.isFailure)
        assertTrue(runCatching { cosine(floatArrayOf(1f, 2f), floatArrayOf(1f)) }.isFailure)
    }

    @Test fun upgradesOptOutAndRoundTrips() {
        val legacy = CompactionSettings.decode("""{"enabled":true}""")
        assertEquals("", legacy.embeddingProfileId)
        val enabled = legacy.copy(embeddingProfileId = "local", embeddingModel = "bge")
        assertEquals(enabled, CompactionSettings.decode(enabled.encode()))
    }
}
