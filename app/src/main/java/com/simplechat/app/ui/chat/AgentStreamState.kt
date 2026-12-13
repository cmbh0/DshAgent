package com.simplechat.app.ui.chat

import com.simplechat.app.agent.AgentEvent
import kotlinx.serialization.Serializable

/**
 * 只挂在本条回复的第一张卡上。记录每个思考段开始时的正文长度；
 * 空 answerStart 表示本轮已有工具，结尾说的话仍属过程，不是收到回执后的结论。
 * 旧版本没有此字段，按原有 round / afterChars 规则读取。
 */
@Serializable
data class ToolTimeline(val thinkingOffsets: List<Int>, val answerStart: Int? = null)

/**
 * 首片决定卡片位置，后续只按本地 id 原地更新。一次只处理一个事件，
 * 不依赖 Compose 帧率，也不按同名工具、参数或可能重复的服务端 id 关联。
 */
internal class AgentStreamState(
    private val imageAspect: (String, String) -> Float = { _, _ -> 1f },
) {
    val content = StringBuilder()
    val reasoning = StringBuilder()
    private val thinkingOffsets = mutableListOf<Int>()
    private var round = 0
    private var roundStart = 0
    private var answerStart: Int? = 0
    var thinking = false
        private set
    var calls: List<ToolCallUi> = emptyList()
        private set

    private fun update(id: String, block: (ToolCallUi) -> ToolCallUi) {
        calls = calls.map { if (it.id == id && it.pending) block(it) else it }
    }

    private fun markTimeline() {
        if (calls.isEmpty()) return
        val timeline = ToolTimeline(thinkingOffsets.toList(), answerStart)
        calls = calls.toMutableList().also { it[0] = it[0].copy(timeline = timeline) }
    }

    fun accept(event: AgentEvent) {
        when (event) {
            is AgentEvent.RoundStart -> {
                thinking = false
                if (content.isNotEmpty() && !content.endsWith("\n")) content.append("\n\n")
                round = event.index - 1
                roundStart = content.length
                answerStart = roundStart
                markTimeline()
            }
            is AgentEvent.Reasoning -> {
                if (event.text.isEmpty()) return
                if (!thinking) {
                    thinking = true
                    if (thinkingOffsets.isNotEmpty()) reasoning.append(ReasoningSeparator)
                    thinkingOffsets.add(content.length)
                    markTimeline()
                }
                reasoning.append(event.text)
            }
            is AgentEvent.Content -> {
                if (event.text.isEmpty()) return
                thinking = false
                content.append(event.text)
            }
            is AgentEvent.ToolPreparing -> {
                if (calls.any { it.id == event.callId }) {
                    event.name?.let { name -> update(event.callId) { it.copy(name = name) } }
                    return
                }
                thinking = false
                answerStart = null
                calls = calls + ToolCallUi(
                    id = event.callId,
                    name = event.name.orEmpty(),
                    summary = "",
                    status = ToolCallUi.Status.PREPARING,
                    afterChars = content.length,
                    round = round,
                    roundStartChars = roundStart,
                    reasoningIndex = thinkingOffsets.lastIndex,
                )
                markTimeline()
            }
            is AgentEvent.ToolReady -> {
                thinking = false
                val call = event.call
                update(call.localId) {
                    it.copy(
                        name = call.name,
                        summary = toolSummary(call.name, call.argumentsJson),
                        argsJson = call.argumentsJson,
                        aspectRatio = imageAspect(call.name, call.argumentsJson),
                    )
                }
            }
            is AgentEvent.ApprovalPending -> update(event.callId) {
                it.copy(status = ToolCallUi.Status.AWAITING, risk = event.request.risk)
            }
            is AgentEvent.ToolStarted -> update(event.call.localId) {
                it.copy(status = ToolCallUi.Status.RUNNING)
            }
            is AgentEvent.ToolFinished -> update(event.callId) {
                it.copy(
                    status = if (event.ok) ToolCallUi.Status.OK else ToolCallUi.Status.FAILED,
                    output = event.output,
                    elapsedMs = event.elapsedMs,
                    diff = event.diff,
                    images = event.files,
                    artifacts = event.artifacts,
                )
            }
            is AgentEvent.Failed -> {
                thinking = false
                calls = calls.settlePending(event.message)
            }
            AgentEvent.Done -> thinking = false
            is AgentEvent.Retrying -> Unit
        }
    }
}

internal fun List<ToolCallUi>.settlePending(message: String): List<ToolCallUi> = map { call ->
    if (call.pending) call.copy(status = ToolCallUi.Status.FAILED, output = message) else call
}
