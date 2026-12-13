package com.simplechat.app.ui.chat

import com.simplechat.app.data.toConversationMode
import com.simplechat.app.data.toStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationModeTest {
    @Test
    fun companionIsExplicitAndToolFreeEvenAfterReload() {
        val companion = ConversationMode.COMPANION.toStorage().toConversationMode()
        assertFalse(companion.usesTools)
        assertEquals(ConversationMode.COMPANION, companion.activeMode)
        assertTrue(ConversationMode.WORK.toStorage().toConversationMode().usesTools)
    }

    @Test
    fun oldBackupsKeepTheirModeNamesAndUsualBehaviour() {
        for (name in listOf("CREATIVE", "ROLEPLAY")) {
            val legacy = name.toConversationMode()
            assertEquals(name, legacy.toStorage())
            assertEquals(ConversationMode.WORK, legacy.activeMode)
            assertTrue(legacy.usesTools)
        }
    }
}
