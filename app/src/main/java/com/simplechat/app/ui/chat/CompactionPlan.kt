package com.simplechat.app.ui.chat

import com.simplechat.app.data.Attachment
import com.simplechat.app.data.CompactionSettings
import com.simplechat.app.data.HistoryRetention
import com.simplechat.app.data.TokenEstimate
import com.simplechat.app.db.CompactionEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** 用同一算法计算界面占用和自动摘要触发条件。不能读有防抖延迟的界面统计。 */
internal fun contextTokens(
    system: String,
    summary: String?,
    outgoing: List<UiMessage>,
): Int {
    val texts = buildList {
        add(system)
        if (summary != null) add(summary)
        outgoing.forEach { add(if (it.role == MessageRole.ASSISTANT) outgoingAssistantText(it) else it.content) }
    }
    return TokenEstimate.ofAll(texts) + outgoing.sumOf { attachmentTokenEstimate(it.attachments) }
}

/** 只允许覆盖到最后一个有内容的回答。正在生成、尚未回答的尾部一律留在原文里。 */
internal fun completedHistory(
    path: List<UiMessage>,
    previous: CompactionEntity?,
): List<UiMessage> {
    val history = orderedOutgoingMessages(path.takeWhile { !it.streaming }, previous)
    val end = history.indexOfLast { it.role == MessageRole.ASSISTANT }
    return history.take(end + 1)
}

private fun summaryText(message: UiMessage): String = buildString {
    append(
        if (message.role == MessageRole.ASSISTANT) outgoingAssistantText(message)
        else ContextSummary.withoutInjectedMemory(message.content),
    )
    message.attachments.forEach { attachment ->
        if (isNotEmpty()) append('\n')
        when (attachment.kind) {
            Attachment.Kind.TEXT -> append(attachment.toPromptBlock())
            Attachment.Kind.IMAGE -> append("[image: ${attachment.name}]")
            Attachment.Kind.FILE -> append("[file: ${attachment.name}]")
        }
    }
}.trim()

internal data class SummaryPrompt(
    val system: String,
    val body: List<UiMessage>,
    val instruction: String,
    val maxOutput: Int,
) {
    // 为 role 和 JSON / 模型消息边界保留少量开销。估算的是实际发送的正文而不是原气泡。
    val estimatedInput: Int
        get() = TokenEstimate.of(system) + TokenEstimate.of(instruction) + 16 +
            body.sumOf { TokenEstimate.of(it.content) + 8 }
}

internal sealed interface SummaryResult {
    data class Ok(val text: String) : SummaryResult
    data class Failed(val detail: String? = null) : SummaryResult
    data object TooLong : SummaryResult
}

internal sealed interface CompactionPreparation {
    data object NotNeeded : CompactionPreparation
    data object TooLong : CompactionPreparation
}

/**
 * 计划与执行使用同一份快照。各段按轮切分，失败时不保存中间结果。
 * 上一份摘要只在最终请求里传一次；分段时先收齐所有结果再合并。
 */
internal class CompactionPlan private constructor(
    val covered: List<UiMessage>,
    val prompts: List<SummaryPrompt>,
    private val previous: String?,
    private val options: CompactionSettings,
    private val english: Boolean,
    private val inputBudget: Int,
) : CompactionPreparation {
    val throughId: String get() = covered.last().id

    suspend fun execute(request: suspend (SummaryPrompt) -> SummaryResult): SummaryResult {
        val partials = mutableListOf<String>()
        suspend fun checked(prompt: SummaryPrompt): SummaryResult {
            currentCoroutineContext().ensureActive()
            if (withContext(Dispatchers.Default) { prompt.estimatedInput > inputBudget }) return SummaryResult.TooLong
            val result = request(prompt)
            currentCoroutineContext().ensureActive()
            return if (result is SummaryResult.Ok && result.text.isBlank()) SummaryResult.Failed() else result
        }

        for (prompt in prompts) {
            when (val result = checked(prompt)) {
                is SummaryResult.Ok -> partials += result.text.trim()
                else -> return result
            }
        }
        val summary = if (partials.size == 1) {
            partials.single()
        } else {
            val merge = SummaryPrompt(
                system = ContextSummary.mergePrompt(previous, partials.size, options.rules, english, options.sections),
                body = emptyList(),
                instruction = ContextSummary.mergeUserMessage(partials, english),
                maxOutput = prompts.first().maxOutput,
            )
            when (val result = checked(merge)) {
                is SummaryResult.Ok -> result.text.trim()
                else -> return result
            }
        }
        return withContext(Dispatchers.Default) {
            if (TokenEstimate.of(summary) > inputBudget) return@withContext SummaryResult.TooLong
            if (!options.reviewEnabled) return@withContext SummaryResult.Ok(summary)
            val review = ContextSummary.dialogueReview(covered, english, options.reviewTitle)
            // 回顾是可选的补充，不应让较小窗口连摘要本身都装不下。
            val full = "$summary\n\n$review"
            SummaryResult.Ok(if (TokenEstimate.of(full) > inputBudget) summary else full)
        }
    }

    companion object {
        private const val MaxChunks = 8
        private const val PreferredChunkSize = 90_000

        fun prepare(
            path: List<UiMessage>,
            previous: CompactionEntity?,
            system: String,
            window: Int,
            outputLimit: Int,
            options: CompactionSettings,
            retention: HistoryRetention,
            automatic: Boolean,
            english: Boolean,
        ): CompactionPreparation {
            val active = previous?.takeIf { it.onPath(path) }
            val candidates = completedHistory(path, active)
            if (candidates.isEmpty()) return CompactionPreparation.NotNeeded
            if (automatic) {
                val used = contextTokens(system, active?.summary, candidates.retainMedia(retention, english))
                val users = candidates.count { it.role == MessageRole.USER }
                if (AutoCompactPolicy.decide(window, used, users, options) == AutoCompactPolicy.Reason.NONE) {
                    return CompactionPreparation.NotNeeded
                }
            }

            // 预留输出与估算误差只决定“怎么压”，不改变触发线。
            val output = minOf(window / 6, 16_384, outputLimit.takeIf { it > 0 } ?: Int.MAX_VALUE)
            val budget = window - output - maxOf(128, window / 32)
            if (output <= 0 || budget <= 0) return CompactionPreparation.TooLong
            val singleSystem = ContextSummary.systemPrompt(active?.summary, options.rules, english, options.sections)
            val instruction = ContextSummary.userMessage(english)
            fun chunkSystem(index: Int, total: Int) =
                ContextSummary.chunkPrompt(index, total, options.rules, english, options.sections)
            fun emptyCost(prompt: String) = SummaryPrompt(prompt, emptyList(), instruction, output).estimatedInput
            val singleLimit = budget - emptyCost(singleSystem)
            val chunkLimit = if (options.chunked) budget - emptyCost(chunkSystem(MaxChunks, MaxChunks))
                else singleLimit

            // 每一段只在新的 user 之前切。若某一轮连单段都放不下，不跨过它继续覆盖。
            val chunks = mutableListOf<List<UiMessage>>()
            val current = mutableListOf<UiMessage>()
            var occupied = 0
            var start = 0
            while (start < candidates.size) {
                var end = start + 1
                while (end < candidates.size && candidates[end].role != MessageRole.USER) end++
                val turn = (start until end).map { index ->
                    val message = candidates[index]
                    UiMessage(message.id, message.role, "#${index + 1}: ${summaryText(message)}")
                }
                val cost = turn.sumOf { TokenEstimate.of(it.content) + 8 }
                val limit = if (chunks.isEmpty()) minOf(singleLimit, chunkLimit) else chunkLimit
                val target = if (options.chunked) minOf(limit, PreferredChunkSize) else limit
                if (current.isNotEmpty() && occupied + cost > target) {
                    chunks += current.toList()
                    current.clear()
                    occupied = 0
                    if (!options.chunked || chunks.size == MaxChunks) break
                }
                if (cost > chunkLimit || (chunks.isEmpty() && cost > singleLimit)) {
                    // 第一轮可能只能使用无需“第 N 段”说明的单次请求。
                    if (chunks.isEmpty() && current.isEmpty() && cost <= singleLimit) chunks += turn
                    break
                }
                current += turn
                occupied += cost
                start = end
            }
            if (current.isNotEmpty()) chunks += current
            if (chunks.isEmpty()) return CompactionPreparation.TooLong
            val prompts = chunks.mapIndexed { index, body ->
                val prompt = if (chunks.size == 1) singleSystem else chunkSystem(index + 1, chunks.size)
                SummaryPrompt(prompt, body, instruction, output)
            }
            return CompactionPlan(
                covered = candidates.take(chunks.sumOf { it.size }),
                prompts = prompts,
                previous = active?.summary,
                options = options,
                english = english,
                inputBudget = budget,
            )
        }
    }
}
