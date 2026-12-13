package com.simplechat.app.agent

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred

/**
 * 同一个 ViewModel 可以有多条后台对话。只允许当前卡片唤醒自己的等待者；
 * 双击、旧卡的回调和另一个对话的取消都不能影响下一次审批。
 */
internal class ApprovalInbox : ApprovalGate {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<ApprovalDecision>>()

    override suspend fun request(request: ApprovalRequest): ApprovalDecision {
        val decision = CompletableDeferred<ApprovalDecision>()
        check(pending.putIfAbsent(request.callId, decision) == null)
        return try {
            decision.await()
        } finally {
            pending.remove(request.callId, decision)
        }
    }

    fun resolve(callId: String, decision: ApprovalDecision): Boolean =
        pending.remove(callId)?.complete(decision) ?: false
}
