package com.simplechat.app.net

/**
 * Chat Completions 可能在 finish_reason 之后才给 usage 和 [DONE]。
 * 允许纯文本流在 EOF 收口，但绝不把断流或截断的参数当成执行授权。
 * Responses 兼容网关发回的 chat chunk 也共用这一规则。
 */
internal class ChatStreamState {
    private var sawTool = false
    private var malformed = false
    private var refused = false
    private var reason: String? = null

    fun accept(result: SseLineParser.Result): List<StreamEvent> = when (result) {
        SseLineParser.Result.Ignore -> emptyList()
        SseLineParser.Result.Done -> finish(explicitDone = true)
        is SseLineParser.Result.Events -> {
            if (result.events.any { it is StreamEvent.ToolCall }) {
                if (reason != null) malformed = true
                sawTool = true
            }
            if (result.malformed) malformed = true
            if (result.refused) refused = true
            result.finishReason?.let {
                if (reason != null && reason != it) malformed = true
                reason = it
            }
            result.events
        }
    }

    fun endOfInput(): List<StreamEvent> = finish(explicitDone = false)

    private fun finish(explicitDone: Boolean): List<StreamEvent> {
        if (!sawTool && reason in setOf("tool_calls", "function_call")) {
            return listOf(StreamEvent.Error("工具调用内容缺失，本轮没有执行。"))
        }
        val stop = when {
            refused || reason in setOf("refusal", "content_filter") -> "refusal"
            reason in setOf("length", "max_tokens") -> "length"
            malformed || (reason == null && !explicitDone) ||
                (reason != null && reason !in setOf("stop", "tool_calls", "function_call")) -> "incomplete"
            else -> null
        }
        return when {
            stop == null -> listOf(StreamEvent.Done)
            sawTool -> listOf(StreamEvent.Error("工具调用响应不完整，本轮没有执行。"))
            // 普通对话仍展示现有正文；不能把它当成完整结果的调用方可检查 Stopped。
            else -> listOf(StreamEvent.Stopped(stop), StreamEvent.Done)
        }
    }
}
