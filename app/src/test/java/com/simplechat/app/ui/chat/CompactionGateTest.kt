package com.simplechat.app.ui.chat

import com.simplechat.app.db.CompactionEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactionGateTest {
    private val previous = CompactionEntity("s", "c", "a1", "prior", 0, 0)
    private val next = previous.copy(throughMessageId = "a2", summary = "new")

    @Test
    fun changedBranchesAndOldGenerationsCannotCommit() = runBlocking {
        val gate = CompactionGate()
        val ticket = gate.next()
        val newer = gate.next()
        val writes = mutableListOf<CompactionEntity>()
        assertFalse(gate.commit(ticket, previous, next, { true }, { writes += it }, { error("delete") }))
        assertFalse(gate.commit(newer, previous, next, { false }, { writes += it }, { error("delete") }))
        assertTrue(writes.isEmpty())
        assertTrue(gate.commit(newer, previous, next, { true }, { writes += it }, { error("delete") }))
        assertEquals(listOf(next), writes)
    }

    @Test
    fun cancelWhileDatabaseSuspendedRestoresPriorSummaryBeforeNewEdit() = runBlocking {
        val gate = CompactionGate()
        val ticket = gate.next()
        val saving = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        val result = async {
            gate.commit(ticket, previous, next, { true }, { entity ->
                saving.complete(Unit)
                release.await()
                writes += entity.summary
            }, { error("deleted prior summary") })
        }
        saving.await()
        val now = gate.next()
        val edit = launch { gate.serialized { writes += "manual edit" } }
        release.complete(Unit)
        assertFalse(result.await())
        edit.join()
        assertTrue(gate.owns(now))
        assertEquals(listOf("new", "prior", "manual edit"), writes)
    }

    @Test
    fun cancelledFirstWriteDoesNotResurrectASummaryAfterReopen() = runBlocking {
        val gate = CompactionGate()
        val ticket = gate.next()
        val writes = mutableListOf<String>()
        val saved = gate.commit(ticket, null, next, { true }, {
            writes += it.id
            gate.next()
        }, { writes.remove(it) })
        assertFalse(saved)
        assertTrue(writes.isEmpty())
    }
}
