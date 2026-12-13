package com.simplechat.app.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * SSE 行解析器。
 *
 * 刻意做成**纯函数、无 IO**：SSE 是整条链路里最容易出边界问题的一环
 * （心跳、注释、分片、脏数据、`[DONE]`、流中错误对象），
 * 抽出来才能用单测穷举，而不是靠联调碰运气。见 `SseLineParserTest`。
 */
internal class SseLineParser(private val json: Json) {

    sealed interface Result {
        /** 解析出若干事件。 */
        data class Events(
            val events: List<StreamEvent>,
            val finishReason: String? = null,
            val malformed: Boolean = false,
            val refused: Boolean = false,
        ) : Result

        /** 收到 `[DONE]`，流正常结束。 */
        data object Done : Result

        /** 空行、心跳注释、未知字段 —— 忽略。 */
        data object Ignore : Result
    }

    fun parse(line: String): Result {
        // 空行
        if (line.isEmpty()) return Result.Ignore
        // SSE 注释/心跳，例如 ": keep-alive"
        if (line.startsWith(":")) return Result.Ignore
        // 只处理 data 字段；event: / id: / retry: 本项目不使用
        if (!line.startsWith(DATA_PREFIX)) return Result.Ignore

        val data = line.substring(DATA_PREFIX.length).trim()
        if (data.isEmpty()) return Result.Ignore
        if (data == DONE) return Result.Done

        return decode(data)
    }

    /** 普通文本仍忽略脏行；含工具的响应必须能识别丢片，不能猜测参数执行。 */
    private fun decode(data: String): Result.Events {
        val element = runCatching { json.parseToJsonElement(data) }.getOrNull()
        val obj = element as? JsonObject ?: return Result.Events(emptyList(), malformed = true)

        // 必须先判错误对象：ChatChunkDto 开了 ignoreUnknownKeys，
        // 会把 {"error":{...}} 成功解析成一个空 choices 的 chunk，
        // 从而让错误被静默吞掉。
        extractErrorMessage(obj)?.let { return Result.Events(listOf(StreamEvent.Error(it))) }

        val chunk = runCatching {
            json.decodeFromJsonElement(ChatChunkDto.serializer(), obj)
        }.getOrNull() ?: return Result.Events(emptyList(), malformed = true)

        val events = mutableListOf<StreamEvent>()

        val choice = chunk.choices.firstOrNull { it.index == 0 }
        choice?.delta?.let { delta ->
            delta.reasoningContent
                ?.takeIf { it.isNotEmpty() }
                ?.let { events += StreamEvent.Reasoning(it) }
            (delta.content?.takeIf { it.isNotEmpty() } ?: delta.refusal)
                ?.takeIf { it.isNotEmpty() }
                ?.let { events += StreamEvent.Content(it) }
            /*
             * 工具调用分片原样上抛，不做合并。
             *
             * 合并需要跨多行累积状态，而这是个纯函数解析器（每行独立、可穷举测试）。
             * 把"拼装"留给上层，解析层只负责"这一行说了什么"。
             */
            delta.toolCalls?.forEach { call ->
                events += StreamEvent.ToolCall(
                    index = call.index,
                    id = call.id?.takeIf { it.isNotBlank() },
                    name = call.function?.name?.takeIf { it.isNotBlank() },
                    arguments = call.function?.arguments,
                )
            }
        }

        chunk.usage?.let {
            events += StreamEvent.Usage(
                promptTokens = it.promptTokens,
                completionTokens = it.completionTokens,
                cacheHitTokens = it.cacheHitTokens,
            )
        }

        return Result.Events(
            events,
            finishReason = choice?.finishReason?.takeIf { it.isNotBlank() },
            refused = !choice?.delta?.refusal.isNullOrEmpty(),
        )
    }

    private fun extractErrorMessage(obj: JsonObject): String? =
        (obj["error"] as? JsonObject)
            ?.get("message")
            ?.let { it as? JsonPrimitive }
            ?.contentOrNull
            ?.takeIf { it.isNotBlank() }

    /** 从非 2xx 响应体里提取可读错误信息。 */
    fun parseErrorMessage(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val obj = runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
        return obj?.let { extractErrorMessage(it) } ?: raw.take(MAX_RAW_ERROR_LENGTH)
    }

    private companion object {
        const val DATA_PREFIX = "data:"
        const val DONE = "[DONE]"
        const val MAX_RAW_ERROR_LENGTH = 300
    }
}
