package com.simplechat.app.ui.chat

import com.simplechat.app.net.ApiStyle
import com.simplechat.app.net.ChatApi
import com.simplechat.app.net.MessageContent
import com.simplechat.app.net.ModelInfo
import com.simplechat.app.net.OutMessageDto
import com.simplechat.app.net.ProviderKind
import com.simplechat.app.net.ReplyBlock
import com.simplechat.app.net.StreamEvent
import com.simplechat.app.net.isOfficialDeepSeekEndpoint
import kotlinx.coroutines.flow.Flow

/** 一次任务固定一套端点和模型，分段期间切换配置不会把后半段送到其他服务。 */
internal class SummaryTransport(
    private val api: ChatApi,
    private val style: ApiStyle,
    private val provider: ProviderKind,
    private val baseUrl: String,
    private val apiKey: String,
    private val model: ModelInfo,
    private val extraHeaders: Map<String, String> = emptyMap(),
) {
    fun stream(prompt: SummaryPrompt): Flow<StreamEvent> {
        if (style == ApiStyle.ANTHROPIC) {
            val instruction = UiMessage("summary-instruction", MessageRole.USER, prompt.instruction)
            return api.streamMessage(
                baseUrl = baseUrl,
                apiKey = apiKey,
                extraHeaders = extraHeaders,
                request = buildAnthropicRequest(
                    model = model.id,
                    systemPrompt = prompt.system,
                    path = prompt.body + instruction,
                    searchEnabled = false,
                    thinkingEnabled = false,
                    requestTitle = false,
                    latestReminder = null,
                    maxTokens = prompt.maxOutput,
                    deepSeekExtensions = isOfficialDeepSeekEndpoint(baseUrl),
                ),
            )
        }
        val request = buildList {
            add(OutMessageDto(role = "system", content = MessageContent.text(prompt.system)))
            prompt.body.forEach {
                val role = if (it.role == MessageRole.USER) "user" else "assistant"
                add(OutMessageDto(role = role, content = MessageContent.text(it.content)))
            }
            add(OutMessageDto(role = "user", content = MessageContent.text(prompt.instruction)))
        }
        if (style == ApiStyle.RESPONSES) {
            return api.streamResponses(
                baseUrl = baseUrl,
                apiKey = apiKey,
                extraHeaders = extraHeaders,
                model = model,
                messages = request,
                thinkingEnabled = false,
                maxTokens = prompt.maxOutput,
            )
        }
        return api.streamChat(
            baseUrl = baseUrl,
            apiKey = apiKey,
            extraHeaders = extraHeaders,
            model = model,
            messages = request,
            thinkingEnabled = false,
            maxTokens = prompt.maxOutput,
            temperature = 0.3,
            provider = provider,
        )
    }
}

/** 网络错误即使跟在已生成的部分正文之后，也不能把半份摘要当成新的历史。 */
internal suspend fun Flow<StreamEvent>.collectSummary(
    onPartial: (String) -> Unit,
): SummaryResult {
    val text = StringBuilder()
    var failure: SummaryResult.Failed? = null
    var done = false
    collect { event ->
        val delta = when (event) {
            is StreamEvent.Content -> event.text
            is StreamEvent.BlockStart -> (event.block as? ReplyBlock.Text)?.text
            is StreamEvent.TextDelta -> event.text
            else -> null
        }
        if (!delta.isNullOrEmpty() && failure == null) {
            text.append(delta)
            onPartial(text.toString())
        }
        when (event) {
            is StreamEvent.Error -> failure = SummaryResult.Failed(event.message)
            is StreamEvent.Stopped -> if (failure == null &&
                event.reason !in listOf(null, "stop", "end_turn", "stop_sequence", "completed")
            ) {
                failure = SummaryResult.Failed(event.reason)
            }
            StreamEvent.Done -> done = true
            else -> Unit
        }
    }
    failure?.let { return it }
    if (!done || text.isBlank()) return SummaryResult.Failed()
    return SummaryResult.Ok(text.toString().trim())
}
