package com.simplechat.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceTakeTest {
    @Test
    fun partialResultsNeverCommitToDraft() {
        assertNull(VoiceTake(held = false, partial = "live").commit)
        assertNull(VoiceTake(held = true, partial = "live").release()?.commit)
    }

    @Test
    fun earlyResultStillWaitsForReleaseAndCanBeCancelled() {
        val held = VoiceTake(held = true, finalText = "done")
        assertNull(held.commit)
        assertEquals("done", held.release()?.commit)
        val cancelling = held.copy(cancelOnRelease = true)
        assertNull(cancelling.commit)
        assertNull(cancelling.release())
        assertEquals("done", cancelling.copy(cancelOnRelease = false).release()?.commit)
    }

    @Test
    fun releaseBeforeRecognitionCommitsOnlyTheFinalResult() {
        val finishing = checkNotNull(VoiceTake(held = true).release())
        assertTrue(finishing.finishing)
        assertNull(finishing.commit)
        assertEquals("done", finishing.copy(finalText = "done").commit)
        assertEquals("done", VoiceTake(held = false, finalText = "done").commit)
    }

    @Test
    fun dictationInsertsAtCaretWithoutEatingExistingDraft() {
        assertEquals("我今天很好" to 3, insertDictation("我很好", 1, " 今天 "))
        assertEquals("one two three" to 8, insertDictation("onethree", 3, "two"))
        assertEquals("one two." to 7, insertDictation("one .", 4, "two"))
        assertEquals("already typed" to 3, insertDictation("already typed", 3, "  "))
    }

    @Test
    fun staleCaretIsBoundedAtEitherEnd() {
        assertEquals("hi there" to 3, insertDictation("there", -1, "hi"))
        assertEquals("hi there" to 8, insertDictation("hi", 99, "there"))
    }
}
