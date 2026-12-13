package com.simplechat.app.ui.history

import com.simplechat.app.db.ConversationEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class HistoryOrderTest {
    private fun chat(id: String, updated: Long, pinTime: Long? = null) = ConversationEntity(
        id = id, title = id, mode = "WORK", provider = "", model = "",
        createdAt = 0L, updatedAt = updated, pinned = pinTime != null, pinnedAt = pinTime,
    )

    @Test
    fun newestPinsAreFirstEvenWhenAnotherChatHasNewerMessages() {
        val groups = groupConversations(
            listOf(
                chat("recent", updated = 99),
                chat("older-pin", updated = 98, pinTime = 7),
                chat("old", updated = 1),
                chat("newer-pin", updated = 2, pinTime = 8),
            ),
        )
        assertEquals(listOf(HistoryGroup.PINNED, HistoryGroup.PLAIN), groups.map { it.first })
        assertEquals(listOf("newer-pin", "older-pin"), groups[0].second.map { it.id })
        assertEquals(listOf("recent", "old"), groups[1].second.map { it.id })
    }

    @Test
    fun importedPinWithoutTimestampFallsBackToUpdatedTime() {
        val history = listOf(chat("backup", 3).copy(pinned = true), chat("pinned", 1, 2))
        assertEquals(listOf("backup", "pinned"), groupConversations(history).single().second.map { it.id })
    }
}
