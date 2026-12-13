package com.simplechat.app.net

import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.OkHttpClient

/**
 * OpenAI 兼容的 SSE 流式客户端。
 *
 * 设计要点：
 * - **不用 Retrofit**：直接 OkHttp + 手写行解析，少一层抽象、少一份反射。
 * - **取消瞬时生效**：通过子 Job 在取消时关闭连接（见 [cancelOnAbort]），
 *   取消时立刻断开 socket，阻塞中的 `readUtf8Line()` 会抛 IOException 而退出。
 *   这是「点停止立刻停」的关键（见设计文档 §5.5）。
 * - **解析逻辑外置**：行解析在 [SseLineParser] 里，纯函数、可单测。
 *
 * ### 断流自动重试（只在"一个字都没收到"时）
 *
 * 服务端偶尔会把流掐断（HTTP/2 `stream was reset: INTERNAL_ERROR`）。这种失败
 * 发生在**任何内容下发之前**时，重发一次是安全的：用户看到的是回答正常出现，
 * 而不是一条英文报错。
 *
 * 反过来，只要已经收到过任何事件就**绝不重发** —— 重发会让同一段回答出现两遍，
 * 那比让用户点一次「重试」更糟。
 */
class SseClient(
    private val client: OkHttpClient,
    private val json: Json,
) {

    private val parser = SseLineParser(json)

    fun stream(
        url: String,
        apiKey: String,
        request: ChatRequestDto,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Flow<StreamEvent> = flow {
        val httpRequest = providerRequest(
            url, apiKey, extraHeaders, ApiStyle.OPENAI,
            payload = json.encodeToString(ChatRequestDto.serializer(), request),
        )

        var attempt = 0
        var emittedAny = false
        while (true) {
            attempt++
            val call = client.providerCall(httpRequest, extraHeaders)
            val handle = call.cancelOnAbort(currentCoroutineContext()[Job])
            try {
                call.execute().use { response ->
                    val source = response.body?.source()
                    if (!response.isSuccessful || source == null) {
                        val raw = runCatching { response.body?.string() }.getOrNull()
                            ?.hideProviderSecrets(apiKey, extraHeaders)
                        // 已知状态码 → 一句人话；否则用服务端自己给的文案；再否则带状态码兜底
                        val serverMessage = parser.parseErrorMessage(raw)
                        android.util.Log.w(ChatStreamLogTag, "HTTP ${response.code}")
                        emit(
                            StreamEvent.Error(
                                message = httpErrorText(response.code, serverMessage),
                                code = response.code,
                                retryable = response.code == 429 || response.code >= 500,
                            ),
                        )
                        return@use
                    }

                    val state = ChatStreamState()
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val line = source.readUtf8Line() ?: break
                        val result = parser.parse(line)
                        if (result is SseLineParser.Result.Ignore) continue
                        for (event in state.accept(result)) {
                            emit(event)
                            emittedAny = true
                            if (event is StreamEvent.Error || event is StreamEvent.Done) return@use
                        }
                    }
                    state.endOfInput().forEach { emit(it) }
                    emittedAny = true
                }
                return@flow
            } catch (e: IOException) {
                // 用户主动取消造成的 IOException 不应报告为错误
                if (!currentCoroutineContext().isActive) return@flow
                if (!emittedAny && attempt < StreamMaxAttempts) {
                    // 一个字都还没发出去 → 重发是安全的（不会出现两份内容）
                    android.util.Log.w(ChatStreamLogTag, "stream reset before any event; retrying", e)
                    delay(StreamRetryDelayMs)
                    continue
                }
                // 原始异常进日志（排查要用），界面拿到的是"连接被中断、请重试"这类人话
                android.util.Log.w(ChatStreamLogTag, "stream interrupted", e)
                emit(StreamEvent.Error(e.networkText(), retryable = true))
                return@flow
            } finally {
                handle.complete()
            }
        }
    }.flowOn(Dispatchers.IO)

}

/** 流式客户端的日志 tag：只记状态码与连接异常，不记录可能回显敏感请求头的响应体，界面上只给人话。 */
internal const val ChatStreamLogTag = "SimpleChat/Stream"

/** 断流重试次数上限（含首次请求）。 */
internal const val StreamMaxAttempts = 2

/** 断流重试前的等待：给上游一点恢复时间，又不至于让用户觉得卡住。 */
internal const val StreamRetryDelayMs = 600L

/**
 * 阻塞读所在的 Job 要等 readUtf8Line 返回后才完成，直接在它的完成回调里
 * 关闭 socket 会互相等待。空子 Job 则在父任务取消时立即完成；正常关闭不取消请求。
 */
internal fun Call.cancelOnAbort(parent: Job?) = Job(parent).also { child ->
    child.invokeOnCompletion { cause -> if (cause != null) this.cancel() }
}
