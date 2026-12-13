package com.simplechat.app.agent

import com.simplechat.app.net.ApiStyle
import com.simplechat.app.net.ChatApi
import com.simplechat.app.net.MessageContent
import com.simplechat.app.net.ModelInfo
import com.simplechat.app.net.OutMessageDto
import com.simplechat.app.net.ProviderKind
import com.simplechat.app.net.SseClient
import com.simplechat.app.net.anthropic.AnthropicApi
import com.simplechat.app.net.responses.ResponsesApi
import com.simplechat.app.ui.chat.AgentStreamState
import com.simplechat.app.ui.chat.ToolCallUi
import com.simplechat.app.ui.chat.settlePending
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 走实际 ChatApi → SSE → AgentRunner → 界面状态。拦截器在本地返回数据，不发网络请求。 */
class AgentStreamTest {
    private val requests = CopyOnWriteArrayList<JsonObject>()

    private fun tool(name: String, run: suspend (JsonObject) -> String) = object : AgentTool {
        override val name = name
        override val description = name
        override val parameters = JsonObject(emptyMap())
        override val mutating = name == "write_file"
        override suspend fun execute(args: JsonObject, ctx: ToolContext) = ToolOutcome.ok(run(args))
    }

    private fun runFixture(
        frames: List<String>,
        tools: List<AgentTool>,
        gate: ApprovalGate? = null,
        style: ApiStyle = ApiStyle.OPENAI,
        provider: ProviderKind = ProviderKind.CUSTOM,
    ) = run {
        val json = ChatApi.defaultJson()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            checkNotNull(request.body).writeTo(buffer)
            val frame = frames[requests.size]
            requests.add(json.parseToJsonElement(buffer.readUtf8()).jsonObject)
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(frame.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        val api = ChatApi(
            client, SseClient(client, json), AnthropicApi(client, json), ResponsesApi(client, json), json,
        )
        AgentRunner(api, tools, maxRounds = frames.size, gate = gate).run(
            baseUrl = "https://fixture.invalid/v1",
            apiKey = "",
            model = ModelInfo("fixture"),
            provider = provider,
            history = listOf(OutMessageDto("user", MessageContent.text("更新笔记"))),
            thinkingEnabled = true,
            reasoningEffort = null,
            maxTokens = null,
            temperature = null,
            topP = null,
            conversationId = "fixture",
            apiStyle = style,
        )
    }

    private fun sse(payload: String) = "data: $payload\n\n"
    private fun delta(fields: String) = sse("""{"choices":[{"delta":{$fields}}]}""")
    private fun call(id: String?, name: String?, args: String, index: Int = 0) = delta(
        """"tool_calls":[{"index":$index,"id":${JsonPrimitive(id)},"function":{"name":${JsonPrimitive(name)},"arguments":${JsonPrimitive(args)}}}]""",
    )
    private val done = sse("[DONE]")
    private val answer = delta(""""content":"完成"""") + done

    @Test
    fun `interleaved fragments write exactly once after approval and return a paired receipt`() = runBlocking {
        val dir = createTempDirectory("agent-stream").toFile()
        val target = dir.resolve("note.txt").apply { writeText("old") }
        try {
            val args = """{"path":"note.txt","content":"新一行\n第二行"}"""
            val first = delta(""""content":"先看"""") +
                call(null, "write_file", args.take(9)) +
                delta(""""reasoning_content":"核对内容"""") +
                delta(""""content":"然后更新"""") +
                call("server-7", null, args.drop(9)) +
                sse("""{"choices":[{"finish_reason":"tool_calls","delta":{}}]}""")
            var writes = 0
            val write = tool("write_file") {
                writes++
                TextEdits.writeVerified(target, checkNotNull(it.text("content")))
                "已校验"
            }
            val approvals = mutableListOf<ApprovalRequest>()
            val gate = ApprovalGate {
                assertEquals("old", target.readText())
                approvals += it
                ApprovalDecision.Allow
            }
            val state = AgentStreamState()
            val events = runFixture(listOf(first, answer), listOf(write), gate, provider = ProviderKind.DEEPSEEK)
                .onEach { state.accept(it) }.toList()

            assertEquals(AgentEvent.Done, events.last())
            assertEquals(1, writes)
            assertEquals("新一行\n第二行", target.readText())
            val pending = approvals.single()
            assertEquals(args, pending.argsJson)
            assertEquals(pending.callId, events.filterIsInstance<AgentEvent.ToolStarted>().single().call.localId)
            assertEquals(pending.callId, events.filterIsInstance<AgentEvent.ToolFinished>().single().callId)
            assertEquals(ToolCallUi.Status.OK, state.calls.single().status)
            assertTrue(events.indexOfFirst { it is AgentEvent.ToolPreparing } <
                events.indexOfFirst { it is AgentEvent.Reasoning })
            assertTrue(events.indexOfFirst { it is AgentEvent.ApprovalPending } <
                events.indexOfFirst { it is AgentEvent.ToolStarted })
            val messages = requests.last().getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "assistant", "tool"), messages.map { it.str("role") })
            assertEquals("先看然后更新", messages[1].str("content"))
            assertEquals("核对内容", messages[1].str("reasoning_content"))
            val dto = messages[1].getValue("tool_calls").jsonArray.single().jsonObject
            assertEquals("server-7", dto.str("id"))
            assertEquals(args, dto.getValue("function").jsonObject.str("arguments"))
            assertEquals("server-7", messages[2].str("tool_call_id"))
            assertEquals("已校验", messages[2].str("content"))
        } finally {
            dir.deleteRecursively()
        }
        Unit
    }

    @Test
    fun `same-name reads finish out of order but keep receipts and the write barrier`() = runBlocking {
        val secondRead = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val read = tool("read_file") { args ->
            val path = checkNotNull(args.str("path"))
            if (path == "a") secondRead.await()
            if (path == "b") secondRead.complete(Unit)
            order += path
            "内容-$path"
        }
        val write = tool("write_file") { order += "写"; "已写" }
        val first = call("a", read.name, """{"path":"a"}""") +
            call("b", read.name, """{"path":"b"}""", 1) +
            call("write", write.name, """{"path":"note.txt","content":"c"}""", 2) +
            call("c", read.name, """{"path":"c"}""", 3) + done
        val events = withTimeout(5_000) {
            runFixture(listOf(first, answer), listOf(read, write), ApprovalGate { ApprovalDecision.Allow }).toList()
        }
        assertEquals(listOf("b", "a", "写", "c"), order)
        val messages = requests.last().getValue("messages").jsonArray.drop(2).map { it.jsonObject }
        assertEquals(listOf("a", "b", "write", "c"), messages.map { it.str("tool_call_id") })
        assertEquals(messages.map { it.str("content") }, events.filterIsInstance<AgentEvent.ToolFinished>().map { it.output })
    }

    @Test
    fun `denied invalid or missing approval never report a running write`() = runBlocking {
        var writes = 0
        var approvals = 0
        val write = tool("write_file") { writes++; "unexpected" }
        val frame = call("invalid", write.name, """{"path":"a""") +
            call("denied", write.name, """{"path":"b","content":"new"}""", 1) + done
        for (gate in listOf(ApprovalGate { approvals++; ApprovalDecision.Deny }, null)) {
            requests.clear()
            val events = runFixture(listOf(frame, answer), listOf(write), gate).toList()
            assertFalse(events.any { it is AgentEvent.ToolStarted })
            assertEquals(listOf(false, false), events.filterIsInstance<AgentEvent.ToolFinished>().map { it.ok })
            val messages = requests.last().getValue("messages").jsonArray.drop(2).map { it.jsonObject }
            assertEquals(listOf("invalid", "denied"), messages.map { it.str("tool_call_id") })
        }
        assertEquals(0, writes)
        assertEquals(1, approvals)
    }

    @Test
    fun `disconnect truncation conflicting ids or errors cannot commit even complete JSON`() = runBlocking {
        val first = call("a", "write_file", """{"path":"a","content":"x"}""")
        val frames = listOf(
            first,
            first + sse("""{"choices":[{"finish_reason":"length"}]}""") + done,
            first + sse("""{"error":{"message":"中断"}}""") + done,
            first + sse("{bad") + done,
            first + call("a", "write_file", "{}", 1) + done,
            first + call("different", "write_file", "{}") + done,
            call("a", null, "{}") + done,
        )
        var writes = 0
        val write = tool("write_file") { writes++; "unexpected" }
        for (frame in frames) {
            requests.clear()
            val state = AgentStreamState()
            val events = runFixture(listOf(frame), listOf(write), ApprovalGate { ApprovalDecision.Allow })
                .onEach { state.accept(it) }.toList()
            assertTrue(events.last() is AgentEvent.Failed)
            assertFalse(events.any { it is AgentEvent.ApprovalPending || it is AgentEvent.ToolStarted })
            assertTrue(state.calls.isNotEmpty() && state.calls.all { it.status == ToolCallUi.Status.FAILED })
        }
        assertEquals(0, writes)
    }

    @Test
    fun `responses parser is per round and repeated done events are idempotent`() = runBlocking {
        fun frame(path: String): String {
            val args = JsonPrimitive("""{"path":"$path"}""")
            val item = """{"type":"function_call","id":"item","call_id":"reused","name":"read_file","arguments":$args}"""
            return sse("""{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"item","name":"read_file"}}""") +
                sse("""{"type":"response.function_call_arguments.done","item_id":"item","arguments":$args}""") +
                sse("""{"type":"response.output_item.done","output_index":0,"item":$item}""") +
                sse("""{"type":"response.completed","response":{"output":[$item]}}""")
        }
        val paths = mutableListOf<String>()
        val read = tool("read_file") {
            val path = checkNotNull(it.str("path"))
            paths += path
            "read:$path"
        }
        val state = AgentStreamState()
        val events = runFixture(
            listOf(frame("a"), frame("b"), sse("""{"type":"response.completed"}""")),
            listOf(read),
            style = ApiStyle.RESPONSES,
        ).onEach { state.accept(it) }.toList()
        assertEquals(AgentEvent.Done, events.last())
        assertEquals(listOf("a", "b"), paths)
        assertEquals(2, state.calls.map { it.id }.distinct().size)
        assertEquals(listOf("read:a", "read:b"), state.calls.map { it.output })
        val input = requests.last().getValue("input").jsonArray.drop(1).map { it.jsonObject }
        assertEquals(listOf("function_call", "function_call_output", "function_call", "function_call_output"),
            input.map { it.str("type") })
        assertTrue(input.all { it.str("call_id") == "reused" })
    }

    @Test
    fun `backpressure preserves all tokens and lifecycle events`() = runBlocking {
        val read = tool("read_file") { "ok" }
        val frame = delta(""""content":"x"""").repeat(384) + call(null, read.name, "{}") + done
        val events = runFixture(listOf(frame, answer), listOf(read)).onEach {
            if (it is AgentEvent.RoundStart) delay(35)
        }.toList()
        assertEquals("x".repeat(384) + "完成", events.filterIsInstance<AgentEvent.Content>().joinToString("") { it.text })
        assertEquals(1, events.filterIsInstance<AgentEvent.ToolFinished>().size)
        assertEquals(AgentEvent.Done, events.last())
    }

    @Test
    fun `cancelling a running call never starts the next write or retries`() = runBlocking {
        val running = CompletableDeferred<Unit>()
        var invocations = 0
        val write = tool("write_file") {
            invocations++
            running.complete(Unit)
            awaitCancellation()
        }
        val frame = call("a", write.name, "{}") + call("b", write.name, "{}", 1) + done
        val state = AgentStreamState()
        val task = launch {
            runFixture(listOf(frame), listOf(write), ApprovalGate { ApprovalDecision.Allow }).collect(state::accept)
        }
        withTimeout(5_000) { running.await(); task.cancelAndJoin() }
        assertEquals(1, invocations)
        assertEquals(1, requests.size)
        val settled = state.calls.settlePending("已停止")
        assertEquals(2, settled.size)
        assertTrue(settled.all { it.status == ToolCallUi.Status.FAILED && it.output == "已停止" })
    }

    @Test
    fun `stale approval and cancelled background request cannot approve a different card`() = runBlocking {
        val gate = ApprovalInbox()
        fun request(id: String) = ApprovalRequest(id, "write_file", ToolRisk.WRITE, "note.txt", "{}")
        val old = async(start = CoroutineStart.UNDISPATCHED) { gate.request(request("old")) }
        val current = async(start = CoroutineStart.UNDISPATCHED) { gate.request(request("new")) }
        old.cancelAndJoin()
        assertFalse(gate.resolve("old", ApprovalDecision.Allow))
        assertFalse(current.isCompleted)
        assertTrue(gate.resolve("new", ApprovalDecision.Deny))
        assertFalse(gate.resolve("new", ApprovalDecision.Allow))
        assertEquals(ApprovalDecision.Deny, current.await())
    }
}
