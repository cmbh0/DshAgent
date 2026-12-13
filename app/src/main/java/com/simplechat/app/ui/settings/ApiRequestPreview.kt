package com.simplechat.app.ui.settings

import com.simplechat.app.data.StoredSettings
import com.simplechat.app.net.ApiStyle
import com.simplechat.app.net.ChatApi
import com.simplechat.app.net.MessageContent
import com.simplechat.app.net.OutMessageDto
import com.simplechat.app.net.ProviderKind
import com.simplechat.app.net.anthropic.anthropicMessagesUrl
import com.simplechat.app.net.chatCompletionsUrl
import com.simplechat.app.net.chatPayload
import com.simplechat.app.net.isOfficialDeepSeekEndpoint
import com.simplechat.app.net.providerRequest
import com.simplechat.app.net.responses.ResponsesPayload
import com.simplechat.app.net.responsesUrl
import com.simplechat.app.ui.chat.MessageRole
import com.simplechat.app.ui.chat.ReasoningLevel
import com.simplechat.app.ui.chat.UiMessage
import com.simplechat.app.ui.chat.buildAnthropicRequest
import kotlinx.serialization.json.Json

// 自定义头可用任意名称传密钥，不能靠匹配 "token" 等关键字来猜。只放行已知的普通标识。
private val visibleHeaders = setOf("user-agent", "x-title", "openai-beta", "anthropic-beta")

/**
 * 用当前配置拼一条普通对话样例；不读历史、预设或人设，不调用网络，不缓存真实请求。
 * 预览与复制共用这个已经脱敏的字符串。地址无效时不能把可能带密钥的异常原文交给 UI。
 */
internal fun apiRequestPreview(stored: StoredSettings, sample: String): String? = runCatching {
    val kind = runCatching { ProviderKind.valueOf(stored.providerId) }.getOrDefault(ProviderKind.DEEPSEEK)
    val baseUrl = stored.baseUrl.ifBlank { kind.defaultBaseUrl }
    require(baseUrl.substringAfter("://").substringBefore('/').isNotBlank() && stored.modelId.isNotBlank())
    val style = stored.resolvedApiStyle
    val level = runCatching { ReasoningLevel.valueOf(stored.reasoningLevelId) }.getOrDefault(ReasoningLevel.OFF)
    val maxTokens = (stored.maxOutputTokens.takeIf { it > 0 } ?: stored.maxTokens).takeIf { it > 0 }
    val messages = listOf(OutMessageDto(role = "user", content = MessageContent.text(sample)))
    val json = Json(ChatApi.defaultJson()) { prettyPrint = true }
    val (url, payload) = when (style) {
        ApiStyle.OPENAI -> chatCompletionsUrl(baseUrl) to json.encodeToString(
            chatPayload(
                model = stored.modelId, messages = messages, provider = kind,
                thinkingEnabled = level.enabled, reasoningEffort = level.apiValue, maxTokens = maxTokens,
                temperature = stored.temperature.toDouble(), topP = stored.topP.toDouble(), fast = stored.fast,
            ),
        )
        ApiStyle.RESPONSES -> responsesUrl(baseUrl) to json.encodeToString(
            ResponsesPayload.build(
                model = stored.modelId, messages = messages,
                thinkingEnabled = level.enabled, reasoningEffort = level.apiValue, maxTokens = maxTokens,
                temperature = stored.temperature.toDouble(), topP = stored.topP.toDouble(),
            ),
        )
        ApiStyle.ANTHROPIC -> anthropicMessagesUrl(baseUrl) to json.encodeToString(
            buildAnthropicRequest(
                model = stored.modelId, systemPrompt = "",
                path = listOf(UiMessage("preview", MessageRole.USER, sample)),
                searchEnabled = false, thinkingEnabled = level.enabled,
                requestTitle = false, latestReminder = null, maxTokens = maxTokens,
                deepSeekExtensions = isOfficialDeepSeekEndpoint(baseUrl),
                temperature = stored.temperature.toDouble(), topP = stored.topP.toDouble(),
            ),
        )
    }
    val hidden = stored.extraHeaders.filterKeys { it.lowercase() !in visibleHeaders }.values + stored.apiKey
    val previewHeaders = stored.extraHeaders.mapValues { (name, value) ->
        if (name.lowercase() in visibleHeaders && hidden.none { it.isNotBlank() && it in value }) value else "***"
    }
    val request = providerRequest(url, if (stored.hasKey) "***" else "", previewHeaders, style, payload)
    val safeUrl = request.url.newBuilder().username("").password("").query(null).fragment(null).build()
    buildString {
        appendLine("${request.method} $safeUrl")
        request.headers.forEach { (name, value) -> appendLine("$name: $value") }
        appendLine()
        append(payload)
    }
}.getOrNull()
