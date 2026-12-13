package com.simplechat.app.net

import com.simplechat.app.net.anthropic.anthropicHeaders
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** 普通对话、Agent、摘要、标题与设置预览都从这里拿相同的 Chat Completions 参数。 */
internal fun chatPayload(
    model: String,
    messages: List<OutMessageDto>,
    provider: ProviderKind,
    thinkingEnabled: Boolean,
    reasoningEffort: String?,
    maxTokens: Int?,
    temperature: Double?,
    topP: Double?,
    fast: Boolean,
    tools: List<ToolSpecDto>? = null,
) = ChatRequestDto(
    model = model,
    messages = messages,
    stream = true,
    thinking = when {
        !provider.supportsThinkingField -> null
        thinkingEnabled -> ThinkingDto.Enabled
        else -> ThinkingDto.Disabled
    },
    reasoningEffort = if (thinkingEnabled) reasoningEffort else null,
    maxTokens = maxTokens,
    temperature = if (thinkingEnabled) null else temperature,
    topP = if (thinkingEnabled) topP else null,
    tools = tools?.takeIf { it.isNotEmpty() },
    toolChoice = if (tools.isNullOrEmpty()) null else "auto",
    fast = if (fast) true else null,
)

private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

/** 只用于模型服务，不给共享的 OkHttp 拦截器塞配置，避免把密钥带到 MCP、语音、绘图等地址。 */
internal fun providerRequest(
    url: String,
    apiKey: String,
    extraHeaders: Map<String, String>,
    style: ApiStyle,
    payload: String? = null,
): Request {
    require(ProviderHeaders.validate(extraHeaders.toList()) == null) { "Invalid custom headers" }
    require(apiKey.all { it in ' '..'~' }) { "Invalid API key" }
    val builder = Request.Builder().url(url).header("User-Agent", ChatApi.USER_AGENT)
    if (style == ApiStyle.ANTHROPIC) {
        anthropicHeaders(apiKey, extraHeaders).forEach { (name, value) -> builder.header(name, value) }
    } else {
        if (apiKey.isNotBlank()) builder.header("Authorization", "Bearer $apiKey")
        extraHeaders.forEach { (name, value) -> builder.header(name, value) }
    }
    if (payload == null) {
        builder.get().removeHeader("Content-Type").header("Accept", "application/json")
    } else {
        builder.post(payload.toRequestBody(jsonMediaType))
            .header("Content-Type", jsonMediaType.toString())
            .header("Accept", "text/event-stream")
    }
    return builder.build()
}

/**
 * OkHttp 跨站跳转只认内置鉴权头，不认识 x-api-key 或用户的任意私有头。
 * 有私有头时拒绝自动跳转；不改变没有自定义头的 OpenAI 端点和共享客户端的行为。
 */
internal fun OkHttpClient.providerCall(request: Request, extraHeaders: Map<String, String>): Call {
    val scoped = if (extraHeaders.isNotEmpty() || request.header("x-api-key") != null) {
        newBuilder().followRedirects(false).build()
    } else this
    return scoped.newCall(request)
}

/** 网关有时把收到的值写回错误消息。先脱敏再截断，避免错误横幅和复制内容泄密。 */
internal fun String.hideProviderSecrets(apiKey: String, extraHeaders: Map<String, String>): String {
    val secrets = (extraHeaders.values + apiKey).filter { it.isNotBlank() }.distinct()
    if (secrets.isEmpty()) return this
    val pattern = secrets.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
    return replace(Regex(pattern), "***")
}
