package com.simplechat.app.skill

import com.simplechat.app.R
import com.simplechat.app.data.AppTextException
import com.simplechat.app.ui.chat.Mentions
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 真实 ZIP + 临时目录，不需要 Android 上下文或网络。 */
class SkillPackageTest {
    @get:Rule val temp = TemporaryFolder()

    private fun zip(vararg files: Pair<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            files.forEach { (path, data) ->
                zip.putNextEntry(ZipEntry(path))
                zip.write(data.toByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun rejected(expected: Int, block: () -> Unit) {
        val error = assertThrows(AppTextException::class.java) { block() }
        assertEquals(expected, error.text.resId)
    }

    private val standard = """
        ---
        name: report
        description: >-
          Build a
          short report.
        license: MIT
        metadata:
          author: 'ACME'
          version: "1.2.0"
          name: not-the-id
        compatibility: Python 3
        allowed-tools: Read
        ---
        # Report
        Read references/guide.md
    """.trimIndent()

    @Test fun standardMetadataAndStandaloneMarkdown() {
        val bytes = ("\uFEFF" + standard.replace("\n", "\r\n")).toByteArray()
        val pkg = SkillPackage.inspect(bytes, temp.root, allowMarkdown = true)
        val candidate = pkg.skills.single()
        assertEquals("report", candidate.id)
        assertEquals("Build a short report.", candidate.manifest.description)
        assertEquals("1.2.0", candidate.manifest.version)
        assertEquals("ACME", candidate.manifest.author)
        assertEquals("Python 3", candidate.manifest.compatibility)
        assertEquals("MIT", candidate.manifest.license)
        assertEquals("Read", candidate.manifest.allowedTools)
        assertTrue(candidate.manifest.body.startsWith("# Report"))
        assertArrayEquals(bytes, candidate.files["SKILL.md"])
        assertFalse(pkg.checked)
        // 同样的正文不是市场下载接口接受的 ZIP。
        rejected(R.string.plugin_bad_zip) { SkillPackage.inspect(bytes, temp.root, expectedId = "report") }
    }

    @Test fun rootAndSourceArchiveAndOriginalDshaLayouts() {
        listOf("SKILL.md", "report-main/skill.md", "project/skills/report/SKILL.md").forEach { path ->
            val pkg = SkillPackage.inspect(zip(path to standard), temp.root, expectedId = "report")
            assertEquals("report", pkg.skills.single().id)
        }
        val legacy = zip("daily/SKILL.md" to "---\nname: 每日总结\nversion: 2.0\n---\n# 内容")
        val skill = SkillPackage.inspect(legacy, temp.root).skills.single()
        assertEquals("daily", skill.id)
        assertEquals("每日总结", skill.manifest.name)
        assertEquals("2.0", skill.manifest.version)
    }

    @Test fun wrappedLocalCollectionInstallsOnlyItsOwnSkillsAndPreservesCompanions() {
        val root = temp.newFolder("skills")
        File(root, "prior").mkdirs()
        File(root, "prior/SKILL.md").writeText("# Already installed")
        val archive = zip(
            "repo-main/README.md" to "not a skill",
            "repo-main/skills/report/SKILL.md" to standard,
            "repo-main/skills/report/scripts/format.py" to "# script text",
            "repo-main/skills/report/assets/template.html" to "<p>Template</p>",
            "repo-main/skills/report/references/guide.md" to "# Guide",
            "repo-main/skills/summary/skill.md" to "# Summary",
        )
        val pkg = SkillPackage.inspect(archive, temp.root)
        assertTrue(pkg.skills.first().hasScripts)
        assertEquals(listOf("prior"), root.list()?.toList())
        val installed = pkg.install(root, emptySet(), setOf("prior")) { error("no change expected") }
        assertEquals(listOf("report", "summary"), installed)
        assertEquals("# script text", File(root, "report/scripts/format.py").readText())
        assertFalse(File(root, "report/scripts/format.py").canExecute())
        assertEquals("<p>Template</p>", File(root, "report/assets/template.html").readText())
        assertEquals("# Guide", File(root, "report/references/guide.md").readText())
        assertEquals("# Summary", File(root, "summary/SKILL.md").readText())
        assertFalse(File(root, "repo-main").exists())
        assertEquals("# Already installed", File(root, "prior/SKILL.md").readText())
    }

    @Test fun wrongMarketIdOrExtraSkillsNeverReachExistingFiles() {
        val old = temp.newFile("SKILL.md").apply { writeText("original") }
        rejected(R.string.plugin_id_mismatch) {
            SkillPackage.inspect(zip("other/SKILL.md" to standard), temp.root, "report")
        }
        rejected(R.string.plugin_id_mismatch) {
            SkillPackage.inspect(zip("report/SKILL.md" to standard, "extra/SKILL.md" to "# extra"), temp.root, "report")
        }
        assertEquals("original", old.readText())
        assertEquals(listOf("SKILL.md"), temp.root.list()?.toList())
    }

    @Test fun digestIsCheckedAgainstExactArchiveBeforeUnpacking() {
        val bytes = zip("report/SKILL.md" to standard)
        val hash = sha256(bytes)
        assertEquals(64, hash.length)
        val pkg = SkillPackage.inspect(bytes, temp.root, "report", hash.uppercase(), "example.org")
        assertTrue(pkg.checked)
        assertEquals("example.org", pkg.sourceHost)
        rejected(R.string.plugin_hash_mismatch) {
            SkillPackage.inspect(bytes, temp.root, "report", "0".repeat(64))
        }
    }

    @Test fun replaceRequiresConfirmationRemovesObsoleteFilesAndRevokesActivation() {
        val root = temp.newFolder("skills")
        val old = File(root, "report").apply { mkdir() }
        File(old, "SKILL.md").writeText("# Old")
        File(old, "obsolete.md").writeText("# Old companion")
        val pkg = SkillPackage.inspect(zip("report/SKILL.md" to standard), temp.root)
        var enabled = setOf("report", "browser")
        rejected(R.string.plugin_review_again) { pkg.install(root, emptySet(), enabled) { enabled = it } }
        assertEquals("# Old", File(old, "SKILL.md").readText())
        assertTrue("report" in enabled)
        pkg.install(root, setOf("report"), enabled) { enabled = it }
        assertEquals(setOf("browser"), enabled)
        assertEquals(standard, File(old, "SKILL.md").readText())
        assertFalse(File(old, "obsolete.md").exists())
        val skill = requireNotNull(SkillParser.parse("report", old, enabled = false))
        val refs = Mentions.parse("@skill:report")
        assertTrue(Mentions.directive(refs, listOf(skill), emptyList()).isEmpty())
        assertTrue(Mentions.directive(refs, listOf(skill.copy(enabled = true)), emptyList()).contains("read_skill"))
    }

    @Test fun failuresBeforeSwapLeaveOriginalPackageUntouched() {
        val root = temp.newFolder("skills")
        File(root, "report").mkdirs()
        File(root, "report/SKILL.md").writeText("# Old")
        val pkg = SkillPackage.inspect(zip("report/SKILL.md" to standard), temp.root)
        rejected(R.string.plugin_write_failed) {
            pkg.install(root, setOf("report"), setOf("report")) { throw java.io.IOException("read-only") }
        }
        assertEquals("# Old", File(root, "report/SKILL.md").readText())
        assertEquals(listOf("skills"), temp.root.list()?.toList())
    }

    @Test fun ambiguousIncompleteAndUnsupportedPackagesAreRejected() {
        rejected(R.string.plugin_ambiguous_package) {
            SkillPackage.inspect(zip("a/review/SKILL.md" to "# A", "b/review/SKILL.md" to "# B"), temp.root)
        }
        rejected(R.string.plugin_ambiguous_package) {
            SkillPackage.inspect(zip("SKILL.md" to standard, "sub/SKILL.md" to "# B"), temp.root)
        }
        rejected(R.string.plugin_bad_path) {
            SkillPackage.inspect(zip("report/SKILL.md" to standard, "../note.txt" to "invalid"), temp.root)
        }
        rejected(R.string.plugin_missing_manifest) { SkillPackage.inspect(zip("README.md" to "# Title"), temp.root) }
        rejected(R.string.plugin_bad_manifest) { SkillPackage.inspect(zip("empty/SKILL.md" to " "), temp.root) }
        rejected(R.string.plugin_builtin) { SkillPackage.inspect(zip("browser/SKILL.md" to "# Other"), temp.root) }
        val archive = zip("report/SKILL.md" to standard)
        rejected(R.string.plugin_bad_zip) { SkillPackage.inspect(archive.copyOf(archive.size - 18), temp.root) }
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun limitsApplyToActualStreamAndExpandedDocument() {
        val bytes = ByteArray(16)
        assertArrayEquals(bytes, bytes.inputStream().readLimited(16))
        rejected(R.string.plugin_size_limit) { bytes.inputStream().readLimited(15) }
        val large = zip("large/SKILL.md" to "a".repeat(512 * 1024 + 1))
        rejected(R.string.plugin_size_limit) { SkillPackage.inspect(large, temp.root) }
    }
}
