package com.simplechat.app.agent

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WorkspaceRoutingTest {
    private val base = Files.createTempDirectory("dsha-routing").toFile().canonicalFile
    private val first = File(base, "first").apply { mkdir() }
    private val second = File(base, "second").apply { mkdir() }
    private val cloud = CloudEnvs.add("test", "https://example.invalid", "")
    private val tools = BuiltinTools.all(OkHttpClient()).associateBy { it.name }
    private val ctx = ToolContext(first, "chat")

    @Before
    fun setUp() {
        Workspace.restore(first.path, WorkspaceKind.DEVICE, "first")
    }

    @After
    fun tearDown() {
        CloudEnvs.remove(cloud.id)
        Rewind.testRoot = null
        Rewind.forget("chat")
        base.deleteRecursively()
    }

    @Test
    fun failedLocalPickKeepsCloudAndSuccessfulPickOnlyClearsThisConversation() {
        CloudEnvs.bind("chat", cloud.id)
        CloudEnvs.bind("other", cloud.id)
        CloudEnvs.setPending(cloud.id)
        val previous = WorkspaceSelection.capture("chat")
        assertTrue(WorkspaceSelection.bind("chat", File(base, "missing").path, WorkspaceKind.DEVICE).isFailure)
        assertTrue(previous.isCurrent())
        assertEquals(first, Workspace.requireRoot())
        assertTrue(WorkspaceSelection.bind("chat", second.path, WorkspaceKind.DEVICE).isSuccess)
        assertFalse(previous.isCurrent())
        assertNull(WorkspaceSelection.activeCloud("chat"))
        assertEquals(second, Workspace.requireRoot())
        assertEquals(cloud.id, WorkspaceSelection.activeCloud("other")?.id)
        assertEquals(cloud.id, WorkspaceSelection.activeCloud(null)?.id)
        assertTrue(WorkspaceSelection.bind(null, first.path, WorkspaceKind.DEVICE).isSuccess)
        assertNull(CloudEnvs.applyPending("new"))
        assertNull(WorkspaceSelection.activeCloud("new"))
    }

    private suspend fun call(name: String, args: String) =
        tools.getValue(name).execute(Json.parseToJsonElement(args) as kotlinx.serialization.json.JsonObject, ctx)

    @Test
    fun staleToolContextCannotWriteToEitherRoot() = runBlocking {
        val selected = WorkspaceSelection.capture("chat")
        WorkspaceSelection.bind("chat", second.path, WorkspaceKind.DEVICE).getOrThrow()
        assertFalse(selected.isCurrent())
        assertTrue(call("write_file", """{"path":"wrong","content":"bad"}""") is ToolOutcome.Failed)
        assertFalse(File(first, "wrong").exists())
        assertFalse(File(second, "wrong").exists())
    }

    @Test
    fun writeEditAndPatchReportActualPathAndReadbackHash() = runBlocking {
        val target = File(first, "dir/文 件.txt")
        val write = call("write_file", """{"path":"dir/文 件.txt","content":"abc"}""") as ToolOutcome.Ok
        val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertTrue(write.output.contains(hash))
        assertTrue(write.output.contains(target.path))
        assertEquals(listOf(target.path), write.artifacts)
        assertEquals(target, Workspace.resolve("file://${target.toURI().rawPath}"))
        val info = call("file_info", """{"path":"dir/文 件.txt","sha256":true}""") as ToolOutcome.Ok
        assertTrue(info.output.contains(hash))
        assertTrue(info.output.contains("3 B"))
        val noop = call("write_file", """{"path":"dir/文 件.txt","content":"abc"}""") as ToolOutcome.Ok
        assertTrue(noop.output.contains("未重复写入"))
        assertFalse(noop.keepSnapshot)
        val edit = call("edit_file", """{"path":"${target.path}","old":"bc","new":"中文"}""") as ToolOutcome.Ok
        assertEquals("a中文", target.readText())
        assertTrue(edit.output.contains(TextEdits.sha256(target)))
        val patch = call("patch_file", """{"path":"dir/文 件.txt","hunks":[{"old":"a","new":"b"},{"old":"中文","new":"!"}]}""") as ToolOutcome.Ok
        assertEquals("b!", target.readText())
        assertTrue(patch.output.contains(TextEdits.sha256(target)))
        assertTrue(call("write_file", """{"path":"empty","content":""}""") is ToolOutcome.Ok)
        assertTrue(call("read_file", """{"path":"empty"}""") is ToolOutcome.Ok)
    }

    @Test
    fun pathsCannotSilentlyLandInShadowDirectories() = runBlocking {
        val shadow = File(first, "storage/emulated/0/other").apply { mkdirs() }
        assertTrue(call("write_file", """{"path":"/storage/emulated/0/other/x","content":"bad"}""") is ToolOutcome.Failed)
        assertFalse(File(shadow, "x").exists())
        assertTrue(call("file_ops", """{"op":"delete","path":".","recursive":true}""") is ToolOutcome.Failed)
        assertTrue(first.isDirectory)
    }

    @Test
    fun recursiveOperationsAndSearchDoNotFollowDirectoryLinks() = runBlocking {
        val inner = File(first, "project").apply { mkdir() }
        val outside = File(second, "outside.txt").apply { writeText("outside") }
        val link = File(inner, "link")
        Files.createSymbolicLink(link.toPath(), second.toPath())
        try {
            assertTrue(call("file_ops", """{"op":"copy","path":"project","to":"copy"}""") is ToolOutcome.Failed)
            assertTrue(call("file_ops", """{"op":"delete","path":"project","recursive":true}""") is ToolOutcome.Failed)
            assertEquals("outside", outside.readText())
            assertTrue(FileSearch.find(first, "**/*.txt").isEmpty())
            assertTrue(FileSearch.grep(first, "outside").hits.isEmpty())
        } finally {
            link.delete()
        }
        Unit
    }

    @Test
    fun changedSourceIsNotOverwrittenAndFailedWriteLeavesNoStagingFile() {
        val file = File(first, "report").apply { writeText("newer") }
        assertTrue(runCatching { TextEdits.writeVerified(file, "changed", expectedBefore = "older") }.isFailure)
        assertEquals("newer", file.readText())
        assertEquals(listOf("report"), first.list()?.toList())
    }

    @Test
    fun rewindOnlyUsesSnapshotsForSelectedRootIncludingLegacyEntries() = runBlocking {
        Rewind.testRoot = File(base, "journal")
        val a = File(first, "a").apply { writeText("before") }
        val b = File(second, "a").apply { writeText("before") }
        val scope = WorkspaceSelection.capture("chat").scope
        for (file in listOf(a, b)) {
            Rewind.commit("chat", Rewind.capture("chat", "m", null, "local", file.path))
            file.writeText("after")
        }
        val report = Rewind.rewind("chat", setOf("m"), scope = scope)
        assertEquals(1, report.changed)
        assertEquals("before", a.readText())
        assertEquals("after", b.readText())
    }
}
