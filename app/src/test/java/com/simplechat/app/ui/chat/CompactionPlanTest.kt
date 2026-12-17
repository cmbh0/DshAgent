package com.simplechat.app.ui.chat

import com.simplechat.app.data.Attachment
import com.simplechat.app.data.CompactionSettings
import com.simplechat.app.data.HistoryRetention
import com.simplechat.app.data.StoredSettings
import com.simplechat.app.data.sameSummaryTarget
import com.simplechat.app.db.CompactionEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactionPlanTest {
    private fun turn(index: Int, answer: String = "answer $index") = listOf(
        UiMessage("u$index", MessageRole.USER, "question $index"),
        UiMessage("a$index", MessageRole.ASSISTANT, answer),
    )

    private fun summary(id: String) = CompactionEntity("s", "c", id, "prior notes", 0, 0)

    private fun plan(
        path: List<UiMessage>,
        previous: CompactionEntity? = null,
        options: CompactionSettings = CompactionSettings(),
        automatic: Boolean = false,
        window: Int = 65_536,
        system: String = "",
    ) = CompactionPlan.prepare(
        path, previous, system, window, 0, options, HistoryRetention(), automatic, english = true,
    )

    @Test
    fun onlyCompleteUserTurnsSinceActiveAnchorCount() {
        val covered = turn(0)
        val completed = (1..15).flatMap { turn(it) }
        val unanswered = turn(16).first()
        val placeholder = turn(16).last().copy(status = MessageStatus.STREAMING)
        val summary = summary("a0")
        val path = covered + completed + unanswered + placeholder
        assertEquals(CompactionPreparation.NotNeeded, plan(path, summary, automatic = true))
        assertEquals("a15", (plan(path, summary) as CompactionPlan).throughId)
        val ready = covered + completed + turn(16) + turn(17).first()
        val plan = plan(ready, summary, automatic = true, window = 1_048_576) as CompactionPlan
        assertEquals("a16", plan.throughId)
        assertEquals(32, plan.covered.size)
        assertEquals("u1", plan.covered.first().id)
        assertTrue(plan.prompts.single().system.contains("prior notes"))
        assertEquals(listOf("u17"), orderedOutgoingMessages(ready, summary("a16")).map { it.id })
        assertEquals(CompactionPreparation.NotNeeded, plan(ready, summary("a16"), automatic = true))
    }

    @Test
    fun staleBranchCannotContributeToTheNextSummary() {
        val plan = plan(turn(1) + turn(2), summary("old")) as CompactionPlan
        assertFalse(plan.prompts.single().system.contains("prior notes"))
        assertEquals("u1", plan.covered.first().id)
    }

    @Test
    fun freshTokenEstimateIncludesSystemAndHonorsAutoOptOut() {
        val history = turn(1)
        val system = "a".repeat(15_000)
        assertEquals(CompactionPreparation.NotNeeded, plan(history, automatic = true, window = 4096))
        assertTrue(plan(history, system = system, automatic = true, window = 4096) is CompactionPlan)
        val off = CompactionSettings(enabled = false)
        assertEquals(CompactionPreparation.NotNeeded, plan(history, options = off, automatic = true, window = 4096, system = system))
        assertTrue(plan(history, options = off) is CompactionPlan)
        assertEquals(CompactionPreparation.TooLong, plan(history, window = 64))
    }

    @Test
    fun attachmentOnlyAndToolOnlyTurnsAreNotLostOrDuplicated() {
        val attachment = Attachment(Attachment.Kind.TEXT, "input.txt", data = "preserve-me")
        val image = Attachment(Attachment.Kind.IMAGE, "pic.jpg", data = "NEVER-SEND-BYTES")
        val file = Attachment(Attachment.Kind.FILE, "movie.mp4", data = "")
        val user = UiMessage("u", MessageRole.USER, "", attachments = listOf(attachment, image, file))
        val tool = ToolCallUi("id", "read_file", "notes.md", status = ToolCallUi.Status.OK)
        val assistant = UiMessage("a", MessageRole.ASSISTANT, "", toolCalls = listOf(tool))
        val plan = plan(listOf(user, assistant)) as CompactionPlan
        val body = plan.prompts.single().body
        assertTrue(body.first().content.startsWith("#1: "))
        assertTrue(body.first().content.contains("preserve-me"))
        assertTrue(body.first().content.contains("pic.jpg"))
        assertTrue(body.first().content.contains("movie.mp4"))
        assertFalse(body.first().content.contains(image.data))
        assertTrue(body.last().content.contains("notes.md"))
        assertEquals(2, body.size)
    }

    @Test
    fun imageAndMediaLimitsCountPreviousUserTurnsWithoutDeletingLocalData() {
        val image = Attachment(Attachment.Kind.IMAGE, "a.png", data = "", path = "local")
        val movie = Attachment(Attachment.Kind.FILE, "a.mp4", mime = "video/mp4", data = "", path = "local")
        val text = Attachment(Attachment.Kind.TEXT, "a.txt", data = "body")
        val file = Attachment(Attachment.Kind.FILE, "a.zip", data = "", path = "local")
        val path = (1..4).flatMap { turn(it) }.dropLast(1).map {
            if (it.role == MessageRole.USER) it.copy(attachments = listOf(image, movie, text, file)) else it
        }
        val out = path.retainMedia(HistoryRetention(), english = true)
        assertEquals(listOf(text, file), out[0].attachments)
        assertEquals(listOf(image, text, file), out[2].attachments)
        assertEquals(path[4], out[4])
        assertEquals(path[6], out[6])
        assertEquals(4, path.first().attachments.size)
        val imageOnly = path.first().copy(content = "", attachments = listOf(image))
        assertTrue(isSendableOutgoing(imageOnly))
        val none = listOf(imageOnly, path[1], path.last()).retainMedia(HistoryRetention(0, 0), true)
        assertEquals("[Image omitted]", none.first().content)
        assertEquals(path.last(), none.last())
    }

    @Test
    fun previousSummaryIsUsedOnceAndOverridesApplyDuringMerge() = runBlocking {
        val history = turn(0) + (1..4).flatMap { turn(it, "z".repeat(5_000)) }
        val options = CompactionSettings(reviewEnabled = false, rules = "my rules")
            .withSection("interaction") { it.copy(enabled = false) }
            .withSection("core_task") { it.copy(title = "Current work", instruction = "custom instruction") }
        val plan = plan(history, summary("a0"), options, window = 4096) as CompactionPlan
        assertTrue(plan.prompts.size > 1)
        assertEquals(history.drop(2).map { it.id }, plan.prompts.flatMap { it.body }.map { it.id })
        val requests = mutableListOf<SummaryPrompt>()
        val result = plan.execute { prompt ->
            requests += prompt
            assertTrue(prompt.estimatedInput + prompt.maxOutput <= 4096)
            assertTrue(prompt.system.contains("[Current work]\ncustom instruction"))
            assertFalse(prompt.system.contains("[Interaction & Scenario]"))
            assertTrue(prompt.system.endsWith("my rules"))
            if (prompt.body.isEmpty()) {
                assertTrue(prompt.system.contains("prior notes"))
                assertTrue(prompt.instruction.contains("partial 1"))
                SummaryResult.Ok("combined")
            } else {
                assertFalse(prompt.system.contains("prior notes"))
                assertEquals(MessageRole.USER, prompt.body.first().role)
                assertEquals(MessageRole.ASSISTANT, prompt.body.last().role)
                SummaryResult.Ok("partial ${requests.size}")
            }
        }
        assertEquals(plan.prompts.size + 1, requests.size)
        assertEquals(SummaryResult.Ok("combined"), result)
    }

    @Test
    fun oversizedTurnKeepsAllPiecesAndTheFinalAnchor() {
        val attachment = Attachment(Attachment.Kind.TEXT, "big", data = "x".repeat(20_000))
        val huge = turn(2).first().copy(content = "", attachments = listOf(attachment))
        val rest = listOf(huge, turn(2).last()) + turn(3)
        val plan = plan(turn(1) + rest, window = 4096) as CompactionPlan
        assertEquals("a3", plan.throughId)
        assertTrue(plan.prompts.all { it.estimatedInput + it.maxOutput <= 4096 })
        assertTrue(plan.prompts.flatMap { it.body }.joinToString("") {
            it.content.removePrefix("[USER] ")
        }.contains("x".repeat(20_000)))
        val text = "段落🌍。文本".repeat(500)
        val parts = splitForSummary(text, 31).toList()
        assertEquals(text, parts.joinToString(""))
        assertTrue(parts.none { it.last().isHighSurrogate() })
    }

    @Test
    fun multiLevelMergeCoversHistoryAndAbortsOnFailure() = runBlocking {
        val history = (1..20).flatMap { turn(it, "z".repeat(5_000)) }
        val plan = plan(history, window = 4096) as CompactionPlan
        assertTrue(plan.prompts.size > 8)
        assertEquals(history, plan.covered)
        var requests = 0
        val result = plan.execute {
            requests++
            if (requests == 2) SummaryResult.Failed("network") else SummaryResult.Ok("partial")
        }
        assertEquals(2, requests)
        assertEquals(SummaryResult.Failed("network"), result)
        assertTrue(plan.execute { SummaryResult.Ok(" ") } is SummaryResult.Failed)
        var oversizedMergeRequests = 0
        assertTrue(plan.execute { prompt ->
            if (prompt.body.isEmpty()) oversizedMergeRequests++
            SummaryResult.Ok("x".repeat(2_000))
        } is SummaryResult.Ok)
        assertTrue(oversizedMergeRequests > 1)
    }

    @Test
    fun reviewTitleAndMemoryCleanupApplyToSingleRequest() = runBlocking {
        val history = listOf(
            UiMessage("u", MessageRole.USER, "<memory>private\ninjection</memory>latest"),
            UiMessage("a", MessageRole.ASSISTANT, "reply"),
        )
        val plan = plan(history, options = CompactionSettings(reviewTitle = "Recap")) as CompactionPlan
        val result = plan.execute {
            assertEquals("#1: latest", it.body.first().content)
            SummaryResult.Ok("result")
        } as SummaryResult.Ok
        assertTrue(result.text.contains("\n\nRecap\n- user: latest"))
        assertFalse(result.text.contains("injection"))
    }

    @Test
    fun disabledReviewCannotBypassOutputLimit() = runBlocking {
        val options = CompactionSettings(reviewEnabled = false)
        val plan = plan(turn(1), options = options, window = 4096) as CompactionPlan
        assertEquals(SummaryResult.TooLong, plan.execute { SummaryResult.Ok("x".repeat(20_000)) })
    }

    @Test
    fun changesToModelOrSummarySettingsInvalidateTheSnapshot() {
        val before = StoredSettings(activeProfileId = "A", modelId = "m")
        assertTrue(before.sameSummaryTarget(before.copy(themeModeId = "dark")))
        assertFalse(before.sameSummaryTarget(before.copy(activeProfileId = "B")))
        assertFalse(before.sameSummaryTarget(before.copy(modelId = "other")))
        assertFalse(before.sameSummaryTarget(before.copy(baseUrl = "https://other.invalid")))
        assertFalse(before.sameSummaryTarget(before.copy(apiStyleId = "RESPONSES")))
        assertFalse(before.sameSummaryTarget(before.copy(compaction = before.compaction.copy(enabled = false))))
        assertFalse(before.sameSummaryTarget(before.copy(retention = HistoryRetention(0, 0))))
    }

    @Test
    fun localizedSectionOverridesAreIndependentAndResetToDefaults() {
        val customized = CompactionSettings()
            .withSection("interaction") { it.copy(enabled = false) }
            .withSection("progress") { it.copy(title = "时间线", instruction = "逐日列出") }
        val text = ContextSummary.systemPrompt(null, "", false, customized.sections)
        assertTrue(text.contains("【时间线】\n逐日列出"))
        assertFalse(text.contains("【互动情节与设定】"))
        assertTrue(text.contains("【关键信息与上下文】"))
        val reset = customized.withSection("progress") { com.simplechat.app.data.SummarySection() }
        val reverted = ContextSummary.systemPrompt(null, "", false, reset.sections)
        assertTrue(reverted.contains("【对话历程与概要】"))
        assertFalse(reverted.contains("【时间线】"))
    }
}
