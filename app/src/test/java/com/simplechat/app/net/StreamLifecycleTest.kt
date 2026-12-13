package com.simplechat.app.net

import com.simplechat.app.agent.ToolCallAccumulator
import com.simplechat.app.net.responses.ResponsesStreamParser
import kotlinx.coroutines.Job
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamLifecycleTest {
    private val parser = ResponsesStreamParser(ChatApi.defaultJson())
    private val accumulator = ToolCallAccumulator()
    private fun consume(vararg frames: String): List<StreamEvent> =
        frames.flatMap { parser.parse(it) }.also { events ->
            events.filterIsInstance<StreamEvent.ToolCall>().forEach { accumulator.accept(it) }
        }

    @Test
    fun `unindexed items do not collide with explicit slots and late ids supersede no id`() {
        consume(
            """{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"A","name":"read_file"}}""",
            """{"type":"response.output_item.added","item":{"type":"function_call","id":"B","name":"read_file"}}""",
            """{"type":"response.function_call_arguments.delta","item_id":"B","delta":"{\"path\":\"b\"}"}""",
            """{"type":"response.function_call_arguments.delta","item_id":"A","delta":"{\"path\":\"a"}""",
            """{"type":"response.function_call_arguments.done","item_id":"A","call_id":"alpha","arguments":"{\"path\":\"a\"}"}""",
            """{"type":"response.output_item.done","item":{"type":"function_call","id":"B","call_id":"beta","arguments":"{\"path\":\"b\"}"}}""",
            """{"type":"response.completed"}""",
        )
        assertEquals(listOf("alpha", "beta"), accumulator.build().map { it.id })
        assertEquals(listOf("""{"path":"a"}""", """{"path":"b"}"""), accumulator.build().map { it.argumentsJson })
    }

    @Test
    fun `response completed with only a snapshot can recover a call`() {
        val events = consume(
            """{"type":"response.completed","response":{"output":[{"type":"function_call","call_id":"c","name":"read_file","arguments":"{\"path\":\"n\"}"}]}}""",
        )
        assertEquals(StreamEvent.Done, events.last())
        assertEquals("c", accumulator.build().single().id)
        assertEquals("""{"path":"n"}""", accumulator.build().single().argumentsJson)
    }

    @Test
    fun `partial mixed and conflicting Responses streams fail closed`() {
        val first = """{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"a","name":"read_file","arguments":"{}"}}"""
        for (last in listOf(
            """{"type":"response.incomplete"}""",
            """{"type":"response.completed","response":{"status":"incomplete"}}""",
            """{"type":"response.function_call_arguments.done","item_id":"a","arguments":"{\"path\":\"x\"}"}""",
            """{"choices":[{"delta":{"content":"other"}}]}""",
            """{"error":{"message":"failed"}}""",
        )) {
            val stream = ResponsesStreamParser(ChatApi.defaultJson())
            stream.parse(first)
            assertTrue(stream.endOfInput().single() is StreamEvent.Error)
            assertTrue(stream.parse(last).any { it is StreamEvent.Error })
        }
    }

    @Test
    fun `chat gateway accepts only first choice and terminates after the usage chunk`() {
        val events = consume(
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"a","function":{"name":"read_file","arguments":"{}"}}]},"finish_reason":"tool_calls"},{"index":1,"delta":{"tool_calls":[{"index":0,"id":"b","function":{"name":"write_file","arguments":"{}"}}]}}]}""",
            """{"choices":[],"usage":{"prompt_tokens":7,"completion_tokens":3}}""",
            "[DONE]",
        )
        assertEquals("a", accumulator.build().single().id)
        assertEquals(StreamEvent.Usage(7, 3, null), events[events.lastIndex - 1])
        assertEquals(StreamEvent.Done, events.last())
    }

    @Test
    fun `plain-text completion signals distinguish truncation and refusal from success`() {
        val chat = SseLineParser(ChatApi.defaultJson())
        val state = ChatStreamState()
        state.accept(chat.parse("""data: {"choices":[{"delta":{"content":"half"}}]}"""))
        assertEquals(listOf(StreamEvent.Stopped("incomplete"), StreamEvent.Done), state.endOfInput())
        state.accept(chat.parse("""data: {"choices":[{"finish_reason":"length"}]}"""))
        assertEquals(listOf(StreamEvent.Stopped("length"), StreamEvent.Done), state.accept(SseLineParser.Result.Done))
        val refused = ChatStreamState()
        refused.accept(chat.parse("""data: {"choices":[{"delta":{"refusal":"no"}}]}"""))
        assertEquals(StreamEvent.Stopped("refusal"), refused.accept(SseLineParser.Result.Done).first())

        assertEquals(StreamEvent.Stopped("incomplete"), parser.endOfInput().first())
        val limited = parser.parse("""{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}}""")
        assertEquals(listOf(StreamEvent.Stopped("length"), StreamEvent.Done), limited)
        parser.parse("""{"type":"response.refusal.delta","delta":"no"}""")
        assertEquals(StreamEvent.Stopped("refusal"), parser.parse("""{"type":"response.completed"}""").first())
    }

    @Test
    fun `aborting the parent cancels the call even before its blocking job finishes`() {
        val client = OkHttpClient()
        fun newCall() = client.newCall(Request.Builder().url("https://fixture.invalid").build())
        val parent = Job()
        val outstanding = newCall()
        val complete = newCall()
        outstanding.cancelOnAbort(parent)
        complete.cancelOnAbort(parent).complete()
        parent.cancel()
        assertTrue(outstanding.isCanceled())
        assertFalse(complete.isCanceled())
    }
}
