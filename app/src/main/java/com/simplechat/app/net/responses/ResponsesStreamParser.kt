package com.simplechat.app.net.responses

import com.simplechat.app.net.ChatStreamState
import com.simplechat.app.net.SseLineParser
import com.simplechat.app.net.StreamEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 每个响应一个解析器。item_id 是输出项的标识，call_id 才是下一轮要回传的工具标识。
 * 有的网关只在 done 才给完整参数，或把 Chat Completions 的 chunk 发到这个端点。
 */
internal class ResponsesStreamParser(private val json: Json) {
    private val arguments = mutableMapOf<Int, StringBuilder>()
    private val itemIndexes = mutableMapOf<String, Int>()
    private val callIndexes = mutableMapOf<String, Int>()
    private val outputIndexes = mutableMapOf<Int, Int>()
    private val chatParser = SseLineParser(json)
    private val chatState = ChatStreamState()
    private var chat = false
    private var malformed = false
    private var refused = false

    fun parse(data: String): List<StreamEvent> {
        val raw = data.trim()
        if (raw.isEmpty()) return emptyList()
        if (raw == "[DONE]") {
            return if (chat) chatState.accept(SseLineParser.Result.Done) else finish()
        }
        val obj = runCatching { json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
        if (obj == null) {
            malformed = true
            return chatState.accept(SseLineParser.Result.Events(emptyList(), malformed = true))
        }
        if (obj.containsKey("choices")) {
            if (arguments.isNotEmpty()) return listOf(incomplete())
            chat = true
            return chatState.accept(chatParser.parse("data: $raw"))
        }

        val response = obj["response"] as? JsonObject
        val error = (response?.get("error") ?: obj["error"]) as? JsonObject
        if (error != null || obj.str("type") in setOf("response.failed", "error", "response.cancelled")) {
            return listOf(StreamEvent.Error(error?.str("message") ?: obj.str("message") ?: "Responses 请求失败"))
        }
        if (chat) return listOf(incomplete())

        if (obj.str("type") in setOf("response.refusal.delta", "response.refusal.done")) refused = true
        return when (obj.str("type")) {
            "response.output_text.delta",
            "response.refusal.delta",
            -> obj.str("delta")?.takeIf { it.isNotEmpty() }
                ?.let { listOf(StreamEvent.Content(it)) }.orEmpty()

            "response.reasoning_summary_text.delta",
            "response.reasoning_text.delta",
            -> obj.str("delta")?.takeIf { it.isNotEmpty() }
                ?.let { listOf(StreamEvent.Reasoning(it)) }.orEmpty()

            "response.output_item.added", "response.output_item.done" -> {
                val item = obj["item"] as? JsonObject ?: return emptyList()
                outputItem(item, obj.int("output_index"), obj.str("item_id"))
            }

            "response.function_call_arguments.delta" -> {
                val index = indexOf(obj.int("output_index"), obj.str("item_id"), obj.str("call_id"))
                val piece = obj.str("delta").orEmpty()
                if (piece.isEmpty()) return emptyList()
                arguments.getValue(index).append(piece)
                listOf(StreamEvent.ToolCall(index, obj.str("call_id"), null, piece))
            }

            "response.function_call_arguments.done" -> {
                val id = obj.str("call_id")
                val index = indexOf(obj.int("output_index"), obj.str("item_id"), id)
                buildList {
                    if (id != null || obj.str("name") != null) {
                        add(StreamEvent.ToolCall(index, id, obj.str("name"), null))
                    }
                    addAll(completeArguments(index, obj.str("arguments").orEmpty(), id))
                }
            }

            "response.completed" -> {
                if (response?.str("status")?.let { it != "completed" } == true) return partial(response)
                buildList {
                    // 极简网关可能只在 completed.output 中返回整条调用。
                    (response?.get("output") as? JsonArray)?.forEachIndexed { index, element ->
                        if (element is JsonObject) addAll(outputItem(element, index))
                    }
                    response?.let { usageOf(it) }?.let { add(it) }
                    addAll(finish())
                }
            }
            "response.incomplete" -> partial(response)
            else -> emptyList()
        }
    }

    fun endOfInput(): List<StreamEvent> =
        if (chat) chatState.endOfInput() else partial(null)

    private fun incomplete() = StreamEvent.Error("Responses 响应不完整，本轮工具没有执行。")

    private fun finish(): List<StreamEvent> =
        if (malformed || refused) partial(null) else listOf(StreamEvent.Done)

    private fun partial(response: JsonObject?): List<StreamEvent> {
        val output = response?.get("output") as? JsonArray
        if (arguments.isNotEmpty() || output?.any { (it as? JsonObject)?.str("type") == "function_call" } == true) {
            return listOf(incomplete())
        }
        val reason = (response?.get("incomplete_details") as? JsonObject)?.str("reason")
        val stop = when {
            refused || reason == "content_filter" -> "refusal"
            reason == "max_output_tokens" -> "length"
            else -> "incomplete"
        }
        return buildList {
            response?.let { usageOf(it) }?.let { add(it) }
            add(StreamEvent.Stopped(stop))
            add(StreamEvent.Done)
        }
    }

    private fun outputItem(item: JsonObject, output: Int?, fallbackId: String? = null): List<StreamEvent> {
        if (item.str("type") != "function_call") return emptyList()
        if (item.str("status") in setOf("incomplete", "failed", "cancelled")) return listOf(incomplete())
        val id = item.str("call_id")
        val index = indexOf(output, item.str("id") ?: fallbackId, id)
        return buildList {
            add(StreamEvent.ToolCall(index, id, item.str("name"), null))
            addAll(completeArguments(index, item.str("arguments").orEmpty(), id))
        }
    }

    /** done 只补尾巴，不重复追加；两个版本互相矛盾时不能猜着写文件。 */
    private fun completeArguments(index: Int, full: String, id: String?): List<StreamEvent> {
        if (full.isEmpty()) return emptyList()
        val accumulated = arguments.getValue(index)
        if (!full.startsWith(accumulated)) return listOf(incomplete())
        val tail = full.substring(accumulated.length)
        if (tail.isEmpty()) return emptyList()
        accumulated.append(tail)
        return listOf(StreamEvent.ToolCall(index, id, null, tail))
    }

    private fun usageOf(response: JsonObject): StreamEvent.Usage? {
        val usage = response["usage"] as? JsonObject ?: return null
        val prompt = usage.int("input_tokens") ?: usage.int("prompt_tokens") ?: 0
        val completion = usage.int("output_tokens") ?: usage.int("completion_tokens") ?: 0
        val cached = (usage["input_tokens_details"] as? JsonObject)?.int("cached_tokens")
        return StreamEvent.Usage(prompt, completion, cached)
    }

    /** 三种坐标可能先后出现。第一次分配的槽位永不移动；跨槽冲突则整批不执行。 */
    private fun indexOf(output: Int?, itemId: String?, callId: String?): Int {
        val item = itemId?.takeIf { it.isNotBlank() }
        val call = callId?.takeIf { it.isNotBlank() }
        val known = listOfNotNull(outputIndexes[output], itemIndexes[item], callIndexes[call]).distinct()
        if (known.size > 1) malformed = true
        var index = known.firstOrNull()
        if (index == null && output == null && item == null && call == null) {
            if (arguments.size > 1) malformed = true
            index = arguments.keys.singleOrNull()
        }
        val slot = index ?: output?.takeUnless { it in arguments }
            ?: generateSequence(0) { it + 1 }.first { it !in arguments }
        if (output != null) {
            if (output !in outputIndexes && slot in outputIndexes.values) malformed = true
            outputIndexes[output] = slot
        }
        if (item != null) {
            if (item !in itemIndexes && slot in itemIndexes.values) malformed = true
            itemIndexes[item] = slot
        }
        if (call != null) callIndexes[call] = slot
        arguments.getOrPut(slot) { StringBuilder() }
        return slot
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull
}
