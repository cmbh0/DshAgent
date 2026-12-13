package com.simplechat.app.ui.chat

import com.simplechat.app.db.CompactionEntity
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 主线程管理世代号；Room 读写共用这把锁。用户取消或编辑摘要时，
 * 已经在落库的旧请求不能复活，旧任务的 finally 也不能清掉下一次的预览。
 */
internal class CompactionGate {
    private var generation = 0L
    private val mutex = Mutex()

    fun next(): Long = ++generation
    fun owns(ticket: Long): Boolean = ticket == generation

    suspend fun <T> serialized(block: suspend () -> T): T = mutex.withLock { block() }

    suspend fun commit(
        ticket: Long,
        previous: CompactionEntity?,
        next: CompactionEntity,
        matches: () -> Boolean,
        save: suspend (CompactionEntity) -> Unit,
        delete: suspend (String) -> Unit,
    ): Boolean = serialized {
        if (!owns(ticket) || !matches()) return@serialized false
        withContext(NonCancellable) {
            save(next)
            if (owns(ticket) && matches()) {
                true
            } else {
                // 保存挂起期间发生了切换、手工编辑或取消。后续操作仍在等锁，先还原。
                if (previous != null) save(previous) else delete(next.id)
                false
            }
        }
    }
}
