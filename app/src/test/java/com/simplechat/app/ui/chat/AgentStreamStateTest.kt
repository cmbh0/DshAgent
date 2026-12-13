package com.simplechat.app.ui.chat

import com.simplechat.app.agent.AgentEvent
import com.simplechat.app.agent.AgentToolCall
import com.simplechat.app.agent.ApprovalRequest
import com.simplechat.app.agent.ToolRisk
import com.simplechat.app.data.ToolCalls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentStreamStateTest {
    private val state = AgentStreamState()
    private fun send(vararg events: AgentEvent) = events.forEach(state::accept)
    private fun flow(calls: List<ToolCallUi> = state.calls) = buildProcessFlow(
        content = state.content.toString(),
        reasoning = state.reasoning.toString(),
        calls = calls,
        streaming = true,
        reasoningStreaming = state.thinking,
        thinkingSeconds = null,
        stopped = false,
    )

    private fun ProcessFlow.describe() = steps.map {
        when (it) {
            is ProcessStep.Text -> it.text
            is ProcessStep.Thinking -> "think:${it.text}"
            is ProcessStep.Tools -> it.calls.joinToString(",") { call -> call.id }
        }
    }

    private fun finish(key: String) = AgentEvent.ToolFinished(key, "read_file", true, "ok-$key", 1)

    @Test
    fun `first fragments anchor calls even between reasoning and text inside the same round`() {
        send(
            AgentEvent.RoundStart(1), AgentEvent.Reasoning("先想"), AgentEvent.Content("读第一份"),
            AgentEvent.ToolPreparing("a", null), AgentEvent.Reasoning("再想"),
            AgentEvent.ToolPreparing("a", "read_file"),
        )
        val live = flow()
        assertEquals(listOf("think:先想", "读第一份", "a", "think:再想"), live.describe())
        assertTrue((live.steps.last() as ProcessStep.Thinking).active)
        assertEquals(ToolCallUi.Status.PREPARING, state.calls.single().status)
        send(
            AgentEvent.Content("读第二份"), AgentEvent.ToolPreparing("b", "read_file"),
            AgentEvent.ToolPreparing("c", "read_file"), AgentEvent.Content("核对后再答"),
        )
        assertEquals("", flow().answer)
        assertFalse(flow().answerStreaming)
        send(
            finish("a"), finish("b"), finish("c"),
            AgentEvent.RoundStart(2), AgentEvent.Reasoning("综合"), AgentEvent.Content("最终答案"),
            AgentEvent.Done,
        )
        val restored = flow(ToolCalls.decode(ToolCalls.encode(state.calls)))
        assertEquals(
            listOf("think:先想", "读第一份", "a", "think:再想", "读第二份", "b,c", "核对后再答", "think:综合"),
            restored.describe(),
        )
        assertEquals("最终答案", restored.answer)
        assertEquals(flow().steps, restored.steps)
        assertEquals(restored.steps.size, restored.steps.map { it.key }.distinct().size)
    }

    @Test
    fun `status replaces in place and an interrupted batch retains earlier results`() {
        val call = AgentToolCall("reused", "write_file", """{"path":"note.txt","content":"a"}""", "slot")
        send(AgentEvent.RoundStart(1), AgentEvent.ToolPreparing("slot", "write_file"), AgentEvent.ToolReady(call))
        val ready = state.calls.single()
        assertEquals("note.txt", ready.summary)
        assertEquals(ToolCallUi.Status.PREPARING, ready.status)
        send(AgentEvent.ApprovalPending("slot", ApprovalRequest(
            "slot", call.name, ToolRisk.WRITE, ready.summary, call.argumentsJson,
        )))
        assertEquals(ToolCallUi.Status.AWAITING, state.calls.single().status)
        send(AgentEvent.ToolStarted(call))
        assertEquals(ToolCallUi.Status.RUNNING, state.calls.single().status)
        send(
            AgentEvent.ToolFinished("slot", call.name, true, "已校验", 12),
            AgentEvent.RoundStart(2),
            AgentEvent.ToolPreparing("slot2", "read_file"),
            AgentEvent.Failed("断流"),
        )
        val restored = ToolCalls.decode(ToolCalls.encode(state.calls))
        assertEquals(listOf("slot", "slot2"), restored.map { it.id })
        assertEquals(listOf("已校验", "断流"), restored.map { it.output })
        assertEquals(listOf(ToolCallUi.Status.OK, ToolCallUi.Status.FAILED), restored.map { it.status })
        assertEquals(ready.afterChars, restored.first().afterChars)
    }

    @Test
    fun `cold restore never shows orphaned approvals or running tools`() {
        val calls = ToolCallUi.Status.entries.map { ToolCallUi(it.name, "read_file", "", status = it) }
        val restored = ToolCalls.decode(ToolCalls.encode(calls))
        assertEquals(calls.size, restored.size)
        assertFalse(restored.any { it.pending })
        assertEquals(1, restored.count { it.status == ToolCallUi.Status.OK })
        assertTrue(restored.first { it.id == "RUNNING" }.output.contains("未确认"))
    }
}
