package com.simplechat.app.ui.chat

import com.simplechat.app.net.ApiStyle
import com.simplechat.app.net.ChatApi
import com.simplechat.app.net.ModelInfo
import com.simplechat.app.net.ProviderKind
import com.simplechat.app.net.SseClient
import com.simplechat.app.net.StreamEvent
import com.simplechat.app.net.anthropic.AnthropicApi
import com.simplechat.app.net.responses.ResponsesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SummaryTransportTest {
    private val prompt = SummaryPrompt(
        "summary instructions",
        listOf(
            UiMessage("u1", MessageRole.USER, "question"),
            UiMessage("a1", MessageRole.ASSISTANT, "answer"),
        ),
        "final instruction",
        512,
    )

    private fun transport(style: ApiStyle, reply: String, check: (String, String) -> Unit): SummaryTransport {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            check(request.url.encodedPath, body)
            assertEquals("marker", request.header("X-Profile"))
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(reply.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        val json = ChatApi.defaultJson()
        val api = ChatApi(client, SseClient(client, json), AnthropicApi(client, json), ResponsesApi(client, json), json)
        return SummaryTransport(
            api, style, ProviderKind.CUSTOM, "https://fixture.invalid/v1", "", ModelInfo("fixture"),
            mapOf("X-Profile" to "marker"),
        )
    }

    @Test
    fun activeProtocolCarriesRealSummaryRequestAndConsumesItsOwnEvents() = runBlocking {
        val fixtures = listOf(
            Triple(ApiStyle.OPENAI, "/chat/completions", """
                data: {"choices":[{"delta":{"content":"notes"}}]}

                data: [DONE]
            """),
            Triple(ApiStyle.RESPONSES, "/responses", """
                data: {"type":"response.output_text.delta","delta":"notes"}

                data: {"type":"response.completed"}
            """),
            Triple(ApiStyle.ANTHROPIC, "/messages", """
                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":"no"}}

                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"tes"}}

                data: {"type":"message_stop"}
            """),
        )
        for ((style, suffix, reply) in fixtures) {
            val client = transport(style, reply.trimIndent() + "\n\n") { path, body ->
                assertTrue(path, path.endsWith(suffix))
                assertTrue(body.contains("summary instructions"))
                assertTrue(body.contains("512"))
                assertTrue(body.indexOf("question") < body.indexOf("answer"))
                assertTrue(body.indexOf("answer") < body.indexOf("final instruction"))
            }
            val previews = mutableListOf<String>()
            val result = client.stream(prompt).collectSummary { previews += it }
            assertEquals(style.name, SummaryResult.Ok("notes"), result)
            assertEquals("notes", previews.last())
        }
    }

    @Test
    fun partialAndBlankSummariesNeverCommit() = runBlocking {
        val part = StreamEvent.Content("fragment")
        val interrupted = listOf(
            flowOf(part),
            flowOf(StreamEvent.Content(" "), StreamEvent.Done),
            flowOf(part, StreamEvent.Error("network"), StreamEvent.Done),
            flowOf(part, StreamEvent.Stopped("max_tokens"), StreamEvent.Done),
            flowOf(part, StreamEvent.Stopped("incomplete"), StreamEvent.Done),
            flowOf(part, StreamEvent.Stopped("refusal"), StreamEvent.Done),
        )
        interrupted.forEach { assertTrue(it.collectSummary {} is SummaryResult.Failed) }
        val reply = """data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"part"}}"""
        val client = transport(ApiStyle.ANTHROPIC, reply + "\n\n") { _, _ -> }
        assertTrue(client.stream(prompt).collectSummary {} is SummaryResult.Failed)
    }

    @Test
    fun cancellationRemainsCancellation() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                flow {
                    emit(StreamEvent.Content("fragment"))
                    throw CancellationException("switched chats")
                }.collectSummary {}
            }
        }
    }
}
