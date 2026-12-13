package com.simplechat.app.agent

import com.simplechat.app.net.FunctionCallDto
import com.simplechat.app.net.StreamEvent
import com.simplechat.app.net.ToolCallDto

/** [id] 只用于协议；[localId] 在第一片到达时就固定，用于界面、审批和快照。 */
data class AgentToolCall(
    val id: String,
    val name: String,
    val argumentsJson: String,
    val localId: String = id,
)

/**
 * 每轮一个累加器。index 是本轮内的槽位，不能用名字或参数去重（两个同名调用
 * 可能都要执行），也不能依赖有时到最后一片才出现的 call_id 排版。
 */
class ToolCallAccumulator(
    private val runId: String = "",
    private val round: Int = 0,
) {
    private class Slot {
        var id: String? = null
        var name: String? = null
        val arguments = StringBuilder()
    }

    private val slots = sortedMapOf<Int, Slot>()
    val isEmpty: Boolean get() = slots.isEmpty()

    fun localId(index: Int): String = "${runId}_${round}_$index"

    /** 只在第一次占位或名字到达时通知界面，不复制、解析未拼完的参数。 */
    fun accept(event: StreamEvent.ToolCall): Boolean {
        val first = event.index !in slots
        val slot = slots.getOrPut(event.index) { Slot() }
        val previousName = slot.name
        event.id?.takeIf { it.isNotBlank() }?.let { id ->
            require(slot.id == null || slot.id == id) { "工具调用 ID 冲突，本批没有执行。" }
            slot.id = id
        }
        event.name?.takeIf { it.isNotBlank() }?.let { name ->
            require(slot.name == null || slot.name == name) { "工具名称冲突，本批没有执行。" }
            slot.name = name
        }
        event.arguments?.let { slot.arguments.append(it) }
        return first || slot.name != previousName
    }

    fun accept(call: ToolCallDto) {
        accept(StreamEvent.ToolCall(call.index, call.id, call.function?.name, call.function?.arguments))
    }

    /** 在任何副作用前检查整批标识，绝不把一个回执关联到两份参数。 */
    fun build(): List<AgentToolCall> {
        val seen = hashSetOf<String>()
        return slots.map { (index, slot) ->
            val name = requireNotNull(slot.name) { "工具调用缺少名称，本批没有执行。" }
            val id = slot.id ?: if (round == 0) "call_$index" else "call_${round}_$index"
            require(seen.add(id)) { "工具调用 ID 重复，本批没有执行。" }
            AgentToolCall(
                id = id,
                name = name,
                argumentsJson = slot.arguments.toString().trim().ifBlank { "{}" },
                localId = localId(index),
            )
        }
    }

    /** 直接复用即将执行的那一份完整调用，避免重新拼装。 */
    fun toDto(calls: List<AgentToolCall> = build()): List<ToolCallDto> = calls.mapIndexed { i, call ->
        ToolCallDto(
            index = i,
            id = call.id,
            type = "function",
            function = FunctionCallDto(name = call.name, arguments = call.argumentsJson),
        )
    }
}
